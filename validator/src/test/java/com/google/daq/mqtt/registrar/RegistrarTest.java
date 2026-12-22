package com.google.daq.mqtt.registrar;

import static com.google.daq.mqtt.TestCommon.ALT_REGISTRY;
import static com.google.daq.mqtt.TestCommon.DEVICE_ID;
import static com.google.daq.mqtt.TestCommon.GATEWAY_ID;
import static com.google.daq.mqtt.TestCommon.MOCK_SITE;
import static com.google.daq.mqtt.TestCommon.REGISTRY_ID;
import static com.google.daq.mqtt.TestCommon.SITE_REGION;
import static com.google.daq.mqtt.util.IotMockProvider.ActionType.BIND_DEVICE_ACTION;
import static com.google.daq.mqtt.util.IotMockProvider.ActionType.BLOCK_DEVICE_ACTION;
import static com.google.daq.mqtt.util.IotMockProvider.ActionType.CONFIG_DEVICE_ACTION;
import static com.google.daq.mqtt.util.IotMockProvider.ActionType.CREATE_DEVICE_ACTION;
import static com.google.daq.mqtt.util.IotMockProvider.ActionType.DELETE_DEVICE_ACTION;
import static com.google.daq.mqtt.util.IotMockProvider.ActionType.UPDATE_DEVICE_ACTION;
import static com.google.daq.mqtt.util.IotMockProvider.MOCK_DEVICE_ID;
import static com.google.udmi.util.GeneralUtils.friendlyStackTrace;
import static com.google.udmi.util.GeneralUtils.ifNotNullThen;
import static com.google.udmi.util.GeneralUtils.ifTrueThen;
import static com.google.udmi.util.SiteModel.MOCK_CLEAN;
import static com.google.udmi.util.SiteModel.MOCK_PROJECT;
import static java.lang.Boolean.TRUE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.daq.mqtt.registrar.LocalDevice.DeviceAction;
import com.google.daq.mqtt.registrar.LocalDevice.DeviceOutcome;
import com.google.daq.mqtt.registrar.LocalDevice.DeviceStatus;
import com.google.daq.mqtt.registrar.Summarizer.CsvSummarizer;
import com.google.daq.mqtt.util.CloudDeviceSettings;
import com.google.daq.mqtt.util.CloudIotManager;
import com.google.daq.mqtt.util.IotMockProvider;
import com.google.daq.mqtt.util.IotMockProvider.ActionType;
import com.google.daq.mqtt.util.IotMockProvider.MockAction;
import com.google.udmi.util.ExceptionList;
import com.google.udmi.util.ExceptionMap;
import com.google.udmi.util.ExceptionMap.ErrorTree;
import com.google.udmi.util.ExceptionMap.ExceptionCategory;
import com.google.udmi.util.JsonUtil;
import com.google.udmi.util.MetadataMapKeys;
import com.google.udmi.util.PubSubReflector;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import org.apache.commons.io.FileUtils;
import org.jetbrains.annotations.NotNull;
import org.junit.Test;
import udmi.schema.CloudModel;
import udmi.schema.CloudModel.ModelOperation;
import udmi.schema.ConfigCloudModel;
import udmi.schema.Credential.Key_format;
import udmi.schema.DiscoveryModel;
import udmi.schema.ExecutionConfiguration;
import udmi.schema.FamilyDiscoveryModel;
import udmi.schema.FamilyLocalnetModel;
import udmi.schema.IotAccess.IotProvider;
import udmi.schema.LocalnetModel;
import udmi.schema.Metadata;
import udmi.schema.Parent;
import udmi.schema.PointPointsetModel;
import udmi.schema.PointsetModel;

/**
 * Test suite for basic registrar functionality.
 */
public class RegistrarTest {

  public static final String REGISTRY_SUFFIX = "%X";
  private static final Set<String> ALLOWED_DEVICE_IDS = ImmutableSet.of("bacnet_29314",
      "bacnet-29138", "AHU-0001");
  private static final Set<String> ILLEGAL_DEVICE_IDS = ImmutableSet.of("bacnet/293124",
      "BACnet@213214");
  private static final Set<String> ALLOWED_POINT_NAMES = ImmutableSet.of("kWh", "Current",
      "analogValue_13", "analogValue-13", "AV_-13", "Electric_L_OrchesTra");
  private static final Set<String> ILLEGAL_POINT_NAMES = ImmutableSet.of("av/13", "av%13", "23,11",
      "IB#12", "qoduwqdwq.jdiwqd");

  @SuppressWarnings("unchecked")
  private static Map<String, String> getCategorySummary(Map<String, Object> summary,
      String severityKey, ExceptionCategory category) {
    if (summary == null) {
      return null;
    }
    Map<String, Object> group = (Map<String, Object>) summary.get(severityKey);
    return group == null ? null : (Map<String, String>) group.get(category.toString());
  }

  private void assertErrorSummaryValidateFailure(Map<String, Object> summary) {
    Map<String, String> validationWarnings = getCategorySummary(
        summary, Registrar.WARNINGS_KEY, ExceptionCategory.validation);
    if (validationWarnings == null || validationWarnings.isEmpty()) {
      fail("Warning summary for validation key is missing or empty: " + summary);
    }
    assertTrue("Expected unwrapped validation message",
        validationWarnings.values().stream()
            .noneMatch(msg -> msg.endsWith("schema violations found")));
  }

  private Registrar getRegistrar(List<String> args) {
    return getRegistrar(false, args);
  }

  private Registrar getRegistrar(boolean cleanRegistry, List<String> args) {
    try {
      List<String> registrarArgs = new ArrayList<>();
      registrarArgs.add(MOCK_SITE);
      registrarArgs.add(cleanRegistry ? MOCK_CLEAN : MOCK_PROJECT);
      ifNotNullThen(args, () -> registrarArgs.addAll(args));
      return new Registrar().processArgs(registrarArgs);
    } catch (Exception e) {
      throw new RuntimeException("While getting test registrar", e);
    }
  }

  @Test
  public void metadataValidateFailureTest() {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute();
    assertErrorSummaryValidateFailure(registrar.getLastErrorSummary());
  }

  @Test
  public void blockDevicesTest() {
    List<MockAction> mockActions = executeRegistrarPopulated(ImmutableList.of("-b"));
    List<MockAction> blockActions = filterActions(mockActions, BLOCK_DEVICE_ACTION);
    assertEquals("block action count", 1, blockActions.size());
    assertEquals("block action distinct devices", blockActions.size(),
        blockActions.stream().map(action -> action.deviceId).collect(
            Collectors.toSet()).size());
    blockActions.forEach(action -> assertEquals("device blocked " + action.deviceId,
        action.deviceId.equals(MOCK_DEVICE_ID), action.data));
  }

  @Test
  public void registryVariantsTests() {
    checkRegistration(false, false, REGISTRY_ID);
    checkRegistration(true, false, ALT_REGISTRY);
    checkRegistration(false, true, REGISTRY_ID + REGISTRY_SUFFIX);
    checkRegistration(true, true, ALT_REGISTRY + REGISTRY_SUFFIX);
  }

  private void checkRegistration(boolean useAlternate, boolean useSuffix, String expectedRegistry) {
    List<String> args = new ArrayList<>();
    ifTrueThen(useAlternate, () -> args.addAll(ImmutableList.of("-a", ALT_REGISTRY)));
    ifTrueThen(useSuffix, () -> args.addAll(ImmutableList.of("-e", REGISTRY_SUFFIX)));
    Registrar registrar = getRegistrar(args);
    File registrarConf = new File("out/registrar_conf.json");
    ExecutionConfiguration writtenConf =
        JsonUtil.loadFileRequired(ExecutionConfiguration.class, registrarConf);
    assertEquals("reconciled registrar_conf.json registry_suffix",
        useSuffix ? REGISTRY_SUFFIX : null, writtenConf.registry_suffix);
    registrar.execute();
    List<MockAction> mockActions = registrar.getMockActions();
    String mockClientString = IotMockProvider.mockClientString(MOCK_PROJECT,
        expectedRegistry, SITE_REGION);
    List<Object> mismatchItems = mockActions.stream().map(action -> action.client)
        .filter(client -> !client.equals(mockClientString))
        .collect(Collectors.toList());
    assertEquals("clients not matching " + mockClientString, ImmutableList.of(), mismatchItems);
  }

  @Test
  public void checkAllowedDeviceIds() {
    Set<String> okAddedIds = new HashSet<>();
    Set<String> trialDeviceIds = Sets.union(ILLEGAL_DEVICE_IDS, ALLOWED_DEVICE_IDS);
    trialDeviceIds.forEach(deviceId -> {
      try {
        Registrar registrar = getRegistrar(ImmutableList.of());
        registrar.execute(() -> {
          Map<String, LocalDevice> localDevices = registrar.getWorkingDevices();
          localDevices.put(deviceId, localDevices.get(DEVICE_ID).duplicate(deviceId));
        });
        okAddedIds.add(deviceId); // Record devices that don't throw an exception.
      } catch (Exception e) {
        System.err.println("Failed: " + deviceId + " because " + friendlyStackTrace(e));
      }
    });
    assertEquals("set of allowed device ids", ALLOWED_DEVICE_IDS, okAddedIds);
  }

  @Test
  public void checkAllowedPointNames() {
    Set<String> okAddedNames = new HashSet<>();
    Set<String> trialPointNames = Sets.union(ILLEGAL_POINT_NAMES, ALLOWED_POINT_NAMES);
    trialPointNames.forEach(pointName -> {
      try {
        Registrar registrar = getRegistrar(ImmutableList.of());
        registrar.execute(() -> {
          Map<String, LocalDevice> localDevices = registrar.getWorkingDevices();
          Metadata metadata = localDevices.get(DEVICE_ID).getMetadata();
          metadata.system.location.site = "US-MTV-900";
          PointPointsetModel pointModel = new PointPointsetModel();
          pointModel.units = "Celsius";
          metadata.pointset.points.put(pointName, pointModel);
        });
        LocalDevice device = registrar.getWorkingDevices().get(DEVICE_ID);
        boolean noneMatch = !device.hasCategory(ExceptionCategory.settings)
            && device.getWarningEntries().stream()
                .map(entry -> entry.getValue().asString())
                .noneMatch(msg -> msg.contains("point names not matching allowed pattern"));
        if (noneMatch) {
          okAddedNames.add(pointName); // Record names that don't throw an exception.
        }
      } catch (Exception e) {
        e.printStackTrace();
        System.err.println("Failed: " + pointName + " because " + friendlyStackTrace(e));
      }
    });
    assertEquals("set of allowed point names", ALLOWED_POINT_NAMES, okAddedNames);
  }

  @Test
  public void pointTypeValidationTest() {
    PointPointsetModel validNumeric = new PointPointsetModel();
    validNumeric.units = "Degrees-Celsius";
    validNumeric.baseline_value = 21.5;

    PointPointsetModel validMultistate = new PointPointsetModel();
    validMultistate.values = Map.of("0.0", "OFF", "1.0", "ON");
    validMultistate.baseline_value = "1.0";

    PointPointsetModel validString = new PointPointsetModel();
    validString.type = "string";
    validString.baseline_value = "NORMAL";

    PointPointsetModel validBinary = new PointPointsetModel();
    validBinary.type = "boolean";
    validBinary.baseline_value = true;

    assertTrue("valid numeric point", isPointModelValid(validNumeric));
    assertTrue("valid multistate point", isPointModelValid(validMultistate));
    assertTrue("valid string point", isPointModelValid(validString));
    assertTrue("valid binary point", isPointModelValid(validBinary));

    PointPointsetModel emptyPoint = new PointPointsetModel();
    assertTrue("empty point rejected", !isPointModelValid(emptyPoint));

    PointPointsetModel dualUnitsType = new PointPointsetModel();
    dualUnitsType.units = "No-units";
    dualUnitsType.type = "boolean";
    assertTrue("units + type rejected", !isPointModelValid(dualUnitsType));

    PointPointsetModel dualValuesType = new PointPointsetModel();
    dualValuesType.values = Map.of("0.0", "OFF", "1.0", "ON");
    dualValuesType.type = "string";
    assertTrue("values + type rejected", !isPointModelValid(dualValuesType));

    PointPointsetModel binaryWithRange = new PointPointsetModel();
    binaryWithRange.type = "boolean";
    binaryWithRange.range_min = 0.0;
    assertTrue("binary with range_min rejected", !isPointModelValid(binaryWithRange));

    PointPointsetModel badMultistateBaseline = new PointPointsetModel();
    badMultistateBaseline.values = Map.of("0.0", "OFF", "1.0", "ON");
    badMultistateBaseline.baseline_value = "ON";
    assertTrue("multistate with value instead of key baseline rejected",
        !isPointModelValid(badMultistateBaseline));

    PointPointsetModel singleValueMultistate = new PointPointsetModel();
    singleValueMultistate.values = Map.of("1.0", "ON");
    assertTrue("multistate with < 2 entries rejected", !isPointModelValid(singleValueMultistate));

    PointPointsetModel badBinaryBaseline = new PointPointsetModel();
    badBinaryBaseline.type = "boolean";
    badBinaryBaseline.baseline_value = "true";
    assertTrue("binary with string baseline rejected", !isPointModelValid(badBinaryBaseline));

    PointPointsetModel invalidType = new PointPointsetModel();
    invalidType.type = "integer";
    assertTrue("invalid point type rejected", !isPointModelValid(invalidType));

    PointPointsetModel validMissing = new PointPointsetModel();
    validMissing.type = "missing";
    assertTrue("valid missing point", isPointModelValid(validMissing));

    PointPointsetModel missingWithRef = new PointPointsetModel();
    missingWithRef.type = "missing";
    missingWithRef.ref = "AV1.present_value";
    assertTrue("missing point with ref rejected", !isPointModelValid(missingWithRef));

    PointPointsetModel missingWithExpr = new PointPointsetModel();
    missingWithExpr.type = "missing";
    missingWithExpr.expr = "AHU-1:supply_air_flowrate_sensor";
    assertTrue("missing point with expr rejected", !isPointModelValid(missingWithExpr));

    PointPointsetModel missingWithWritable = new PointPointsetModel();
    missingWithWritable.type = "missing";
    missingWithWritable.writable = true;
    assertTrue("missing point with writable rejected", !isPointModelValid(missingWithWritable));

    PointPointsetModel missingWithBaseline = new PointPointsetModel();
    missingWithBaseline.type = "missing";
    missingWithBaseline.baseline_value = 0;
    assertTrue("missing point with baseline_value rejected",
        !isPointModelValid(missingWithBaseline));

    PointPointsetModel missingWithRange = new PointPointsetModel();
    missingWithRange.type = "missing";
    missingWithRange.range_min = 0.0;
    assertTrue("missing point with range_min rejected", !isPointModelValid(missingWithRange));

    PointPointsetModel validExprOnly = new PointPointsetModel();
    validExprOnly.expr = "US-MTV_1:supply_air_flowrate_sensor";
    assertTrue("valid expr-only point with underscore device id",
        isPointModelValid(validExprOnly));

    PointPointsetModel validArithmeticExpr = new PointPointsetModel();
    validArithmeticExpr.expr =
        "VAV-3:supply_air_flowrate_sensor - VAV-1:supply_air_flowrate_sensor";
    assertTrue("valid arithmetic expr-only point", isPointModelValid(validArithmeticExpr));

    PointPointsetModel validExprWithUnits = new PointPointsetModel();
    validExprWithUnits.expr =
        "(AHU-1:supply_air_flowrate_sensor + AHU-2:supply_air_flowrate_sensor) / 2";
    validExprWithUnits.units = "Liters-per-second";
    assertTrue("valid arithmetic expr point with units", isPointModelValid(validExprWithUnits));

    PointPointsetModel blankExpr = new PointPointsetModel();
    blankExpr.expr = "   ";
    assertTrue("blank expr rejected", !isPointModelValid(blankExpr));

    PointPointsetModel exprOnlyWithBaseline = new PointPointsetModel();
    exprOnlyWithBaseline.expr = "AHU-1:supply_air_flowrate_sensor";
    exprOnlyWithBaseline.baseline_value = 10.0;
    assertTrue("expr-only point with baseline_value rejected",
        !isPointModelValid(exprOnlyWithBaseline));

    PointPointsetModel exprOnlyWithRange = new PointPointsetModel();
    exprOnlyWithRange.expr = "AHU-1:supply_air_flowrate_sensor";
    exprOnlyWithRange.range_min = 0.0;
    assertTrue("expr-only point with range_min rejected", !isPointModelValid(exprOnlyWithRange));
  }

  @Test
  public void missingAndExprPointsExcludedFromConfigTest() {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      LocalDevice device = registrar.getWorkingDevices().get(DEVICE_ID);
      Metadata metadata = device.getMetadata();

      PointPointsetModel missingPoint = new PointPointsetModel();
      missingPoint.type = "missing";
      metadata.pointset.points.put("missing_sensor", missingPoint);

      PointPointsetModel exprPoint = new PointPointsetModel();
      exprPoint.expr = "VAV-3:supply_air_flowrate_sensor - VAV-1:supply_air_flowrate_sensor";
      metadata.pointset.points.put("calculated_sensor", exprPoint);
    });

    LocalDevice device = registrar.getWorkingDevices().get(DEVICE_ID);
    udmi.schema.Config config =
        com.google.daq.mqtt.util.ConfigManager.configFrom(device.getMetadata()).deviceConfig();
    assertTrue("regular point remains in config",
        config.pointset.points.containsKey("filter_alarm_pressure_status"));
    assertTrue("missing point stripped from config",
        !config.pointset.points.containsKey("missing_sensor"));
    assertTrue("expr point stripped from config",
        !config.pointset.points.containsKey("calculated_sensor"));
  }

  @Test
  public void dboExternalProcessorTest() throws Exception {
    File tempOut = java.nio.file.Files.createTempDirectory("dbo_ext_test").toFile();
    tempOut.deleteOnExit();

    Metadata metadata = new Metadata();
    metadata.system = new udmi.schema.SystemModel();
    metadata.system.guid = "11111111-2222-3333-4444-555555555555";
    metadata.localnet = new LocalnetModel();
    metadata.localnet.families = new HashMap<>();
    FamilyLocalnetModel bacnet = new FamilyLocalnetModel();
    bacnet.name = "VAV-BAC-99";
    metadata.localnet.families.put("bacnet", bacnet);
    metadata.externals = new HashMap<>();
    udmi.schema.LinkExternalsModel dboLink = new udmi.schema.LinkExternalsModel();
    dboLink.type = ImmutableList.of("HVAC/VAV_SD", "HVAC/DMP");
    dboLink.label = "LEGACY-LABEL";
    metadata.externals.put("dbo", dboLink);

    com.google.udmi.util.SiteDevice siteDevice = new com.google.udmi.util.SiteDevice() {
      @Override
      public String getDeviceId() {
        return "VAV-99";
      }

      @Override
      public Metadata getMetadata() {
        return metadata;
      }

      @Override
      public File getOutDir() {
        return tempOut;
      }
    };

    new com.google.daq.mqtt.external.DboExternalProcessor(null).process(siteDevice);
    File dboFile = new File(tempOut, "building_config.json");
    com.google.daq.mqtt.external.BuildingConfig written =
        JsonUtil.loadFileRequired(com.google.daq.mqtt.external.BuildingConfig.class, dboFile);
    udmi.schema.BuildingConfigEntity entity =
        written.get("11111111-2222-3333-4444-555555555555");
    assertNotNull("DBO entity written", entity);
    assertEquals("prefers localnet.families.bacnet.name", "VAV-BAC-99", entity.code);
    assertEquals("preserves multi-type list",
        ImmutableList.of("HVAC/VAV_SD", "HVAC/DMP"), entity.type);
    dboFile.delete();
    tempOut.delete();
  }

  @Test
  public void deviceGuidValidationAndGetterTest() {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute();
    LocalDevice sns4 = registrar.getWorkingDevices().get("SNS-4");
    assertEquals("0060917f-8c21-47c4-b011-52521085fdc3", sns4.getDeviceGuid());

    LocalDevice ahu1 = registrar.getWorkingDevices().get(DEVICE_ID);
    ahu1.getMetadata().system.guid = "NOT-A-UUID";
    try {
      ahu1.validateEnvelope(REGISTRY_ID, "ZZ-TRI-FECTA");
      fail("Expected invalid system.guid to fail envelope validation");
    } catch (IllegalStateException expected) {
      assertTrue(friendlyStackTrace(expected).contains("deviceGuid"));
    }
  }

  private boolean isPointModelValid(PointPointsetModel pointModel) {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      Map<String, LocalDevice> localDevices = registrar.getWorkingDevices();
      Metadata metadata = localDevices.get(DEVICE_ID).getMetadata();
      metadata.system.location.site = "US-MTV-900";
      metadata.pointset.points.put("test_typed_point", pointModel);
    });
    LocalDevice device = registrar.getWorkingDevices().get(DEVICE_ID);
    return !device.hasCategory(ExceptionCategory.settings)
        && !device.hasCategory(ExceptionCategory.validation);
  }

  @Test
  public void transitiveUpdate() {
    List<MockAction> baseMocked = executeRegistrarClean(ImmutableList.of(GATEWAY_ID));
    List<MockAction> baseCreate = filterActions(baseMocked, CREATE_DEVICE_ACTION);
    assertEquals("Devices created directly", 1, baseCreate.size());

    List<MockAction> transitiveMocked = executeRegistrarClean(ImmutableList.of("-T", GATEWAY_ID));
    List<MockAction> transitiveCreate = filterActions(transitiveMocked, CREATE_DEVICE_ACTION);
    assertEquals("Devices created transitively", 4, transitiveCreate.size());

    int transitiveCreates = transitiveCreate.stream()
        .filter(mock -> !mock.deviceId.equals(GATEWAY_ID)).toList().size();
    assertEquals("Transitive devices", 3, transitiveCreates);
  }

  @Test
  public void basicUpdates() {
    List<MockAction> mockActions = executeRegistrarPopulated(ImmutableList.of());

    List<MockAction> blockActions = filterActions(mockActions, BLOCK_DEVICE_ACTION);
    assertEquals("block action count", 0, blockActions.size());

    List<MockAction> createActions = filterActions(mockActions, CREATE_DEVICE_ACTION);
    assertEquals("Devices created", 2, createActions.size());

    List<MockAction> deleteActions = filterActions(mockActions, DELETE_DEVICE_ACTION);
    assertEquals("Devices deleted", 2, deleteActions.size());

    List<MockAction> updateActions = filterActions(mockActions, UPDATE_DEVICE_ACTION);
    assertEquals("Devices updated", 4, updateActions.size());

    assertTrue("all devices not blocked", updateActions.stream().allMatch(this::isNotBlocking));
    List<MockAction> bindActions = filterActions(mockActions, BIND_DEVICE_ACTION);
    assertEquals("bind actions", 1, bindActions.size());
    assertTrue("bind gateway",
        bindActions.stream().allMatch(action -> action.data.equals("GAT-123")));
    assertEquals("bind devices", ImmutableSet.of("AHU-22"),
        bindActions.stream().map(action -> action.deviceId).collect(
            Collectors.toSet()));
  }

  @Test
  public void scanAddrMismatchHandlingTest() {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      Map<String, LocalDevice> localDevices = registrar.getWorkingDevices();
      LocalDevice device = localDevices.get(DEVICE_ID);
      Metadata metadata = device.getMetadata();
      if (metadata.localnet == null) {
        metadata.localnet = new LocalnetModel();
      }
      if (metadata.localnet.families == null) {
        metadata.localnet.families = new HashMap<>();
      }
      FamilyLocalnetModel familyModel = new FamilyLocalnetModel();
      familyModel.addr = "2C:58:B9:6C:7A:88"; // Uppercase MAC address
      metadata.localnet.families.put("ether", familyModel);
    });

    LocalDevice device = registrar.getWorkingDevices().get(DEVICE_ID);
    assertNotNull("Generated config should exist despite scan_addr validation error",
        device.getSettings().config);
    assertTrue("Device should record schema violation for scan_addr mismatch",
        device.hasCategory(ExceptionCategory.schema));
  }

  @Test
  public void invalidGatewayIdTest() {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      Map<String, LocalDevice> localDevices = registrar.getWorkingDevices();
      localDevices.get("SNS-8").getMetadata().gateway.gateway_id = "GAT-100";
    });

    LocalDevice device = registrar.getWorkingDevices().get("SNS-8");
    assertTrue("Device should record proxy error for nonexistent gateway_id",
        device.hasCategory(ExceptionCategory.proxy));
  }

  @Test
  public void localnetWithoutFamiliesTest() {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      LocalnetModel parentOnly = new LocalnetModel();
      parentOnly.parent = new Parent();
      parentOnly.parent.target = GATEWAY_ID;
      parentOnly.parent.family = "hardwired";
      Map<String, LocalDevice> localDevices = registrar.getWorkingDevices();
      localDevices.get("SNS-8").getMetadata().localnet = parentOnly;
      localDevices.get(GATEWAY_ID).getMetadata().localnet.families = null;
    });

    for (String deviceId : ImmutableList.of("SNS-8", GATEWAY_ID)) {
      LocalDevice device = registrar.getWorkingDevices().get(deviceId);
      assertEquals(deviceId + " should have no errors", Set.of(), device.getTreeChildren());
      assertNotNull(deviceId + " generated config should exist", device.getSettings().config);
      assertNull(deviceId + " generated config.localnet should be null when families is omitted",
          device.deviceConfigObject().localnet);
    }
  }

  @Test
  public void credentialsPreservedOnSettingsErrorTest() {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      Map<String, LocalDevice> localDevices = registrar.getWorkingDevices();
      Metadata metadata = localDevices.get(GATEWAY_ID).getMetadata();
      metadata.pointset.points.put(null, new PointPointsetModel());
    });

    LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
    assertTrue("Gateway should record settings error for null point name",
        gateway.hasErrorCategory(ExceptionCategory.settings));
    assertTrue("Settings error should be recorded as an error", gateway.hasErrors());
    assertEquals("Gateway should have ERROR status", DeviceStatus.ERROR, gateway.getStatus());
    assertGatewayCredentialsPreserved(registrar, gateway);
  }

  @Test
  public void credentialsPreservedOnValidationWarningTest() {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      Map<String, LocalDevice> localDevices = registrar.getWorkingDevices();
      Metadata metadata = localDevices.get(GATEWAY_ID).getMetadata();
      PointPointsetModel blankUnitsPoint = new PointPointsetModel();
      blankUnitsPoint.units = "";
      metadata.pointset.points.put("bad_blank_units_point", blankUnitsPoint);
    });

    LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
    assertTrue("Gateway should record validation warning for blank units",
        gateway.hasWarningCategory(ExceptionCategory.validation));
    assertFalse("Blank units should not be recorded as an error", gateway.hasErrors());
    assertEquals("Gateway should have WARNING status", DeviceStatus.WARNING, gateway.getStatus());
    assertGatewayCredentialsPreserved(registrar, gateway);
  }

  private void assertGatewayCredentialsPreserved(Registrar registrar, LocalDevice gateway) {
    assertEquals("Gateway settings should still load public key credentials",
        1, gateway.getSettings().credentials.size());
    assertEquals("Gateway credential format should be ES256",
        Key_format.ES_256, gateway.getSettings().credentials.get(0).key_format);

    List<CloudModel> pushedModels = registrar.getMockActions().stream()
        .filter(action -> GATEWAY_ID.equals(action.deviceId)
            && (action.action == UPDATE_DEVICE_ACTION || action.action == CREATE_DEVICE_ACTION))
        .map(action -> (CloudModel) action.data)
        .toList();
    assertEquals("Gateway should be pushed to IoT provider once", 1, pushedModels.size());
    assertNotNull("Pushed CloudModel credentials must not be null",
        pushedModels.get(0).credentials);
    assertEquals("Pushed CloudModel must retain public key credentials",
        1, pushedModels.get(0).credentials.size());
    assertEquals("Pushed CloudModel credential format should be ES256",
        Key_format.ES_256, pushedModels.get(0).credentials.get(0).key_format);
  }

  @Test
  public void grefPreservesRegistryIdUserNameTest() {
    new Registrar().processArgs(
        ImmutableList.of(MOCK_SITE, "//gref/" + MOCK_PROJECT + "+" + REGISTRY_ID));
    File registrarConf = new File("out/registrar_conf.json");
    ExecutionConfiguration writtenConf =
        JsonUtil.loadFileRequired(ExecutionConfiguration.class, registrarConf);
    assertEquals("gref should remain gref", IotProvider.GREF, writtenConf.iot_provider);
    assertEquals("gref should preserve registry_id user_name",
        REGISTRY_ID, writtenConf.user_name);
  }

  @Test
  public void grefPreservesExplicitUserNameTest() {
    new Registrar().processArgs(
        ImmutableList.of(MOCK_SITE, "//gref/" + MOCK_PROJECT + "+custom-user"));
    File registrarConf = new File("out/registrar_conf.json");
    ExecutionConfiguration writtenConf =
        JsonUtil.loadFileRequired(ExecutionConfiguration.class, registrarConf);
    assertEquals("gref should remain gref", IotProvider.GREF, writtenConf.iot_provider);
    assertEquals("gref should preserve explicit user_name",
        "custom-user", writtenConf.user_name);
  }

  @Test
  public void reflectTopicOptionAndResolutionTest() {
    String customTopic = "udmi_reflect+zz-tri-fecta";
    Registrar registrar = new Registrar().processArgs(ImmutableList.of(
        MOCK_SITE, "//gref/" + MOCK_PROJECT + "+zz-tri-fecta",
        "--reflect_topic=" + customTopic));
    assertEquals("reflect_topic parsed from CLI", customTopic, registrar.getReflectTopic());
    try {
      registrar.execute();
      assertEquals("resolved topic without namespace",
          customTopic, PubSubReflector.resolveReflectTopic(null));
      assertEquals("resolved topic with namespace",
          "ns1~" + customTopic, PubSubReflector.resolveReflectTopic("ns1"));
    } finally {
      PubSubReflector.setReflectTopic(null);
    }
    assertEquals("default reflect topic without namespace",
        "udmi_reflect", PubSubReflector.resolveReflectTopic(null));
    assertEquals("default reflect topic with namespace",
        "ns1~udmi_reflect", PubSubReflector.resolveReflectTopic("ns1"));
  }

  @Test
  public void privateKeyNotUploadedToCloudMetadataTest() {
    List<MockAction> mockActions = executeRegistrarPopulated(ImmutableList.of());
    List<MockAction> deviceWrites = mockActions.stream()
        .filter(action -> action.action == UPDATE_DEVICE_ACTION
            || action.action == CREATE_DEVICE_ACTION)
        .toList();
    assertFalse("Expected device create/update actions", deviceWrites.isEmpty());

    for (MockAction action : deviceWrites) {
      CloudModel model = (CloudModel) action.data;
      assertNotNull("CloudModel metadata should not be null for " + action.deviceId,
          model.metadata);
      assertFalse("Private key_bytes must not be uploaded for " + action.deviceId,
          model.metadata.containsKey(MetadataMapKeys.KEY_BYTES_KEY));
      assertFalse("Private key_algorithm must not be uploaded for " + action.deviceId,
          model.metadata.containsKey(MetadataMapKeys.KEY_ALGORITHM_KEY));
    }

    CloudModel gatewayModel = deviceWrites.stream()
        .filter(action -> GATEWAY_ID.equals(action.deviceId))
        .map(action -> (CloudModel) action.data)
        .findFirst()
        .orElseThrow();
    assertEquals("Gateway public key credentials must still be uploaded",
        1, gatewayModel.credentials.size());
    assertEquals("Gateway credential format should be ES256",
        Key_format.ES_256, gatewayModel.credentials.get(0).key_format);

    CloudIotManager manager = new CloudIotManager(MOCK_PROJECT, new File(MOCK_SITE),
        null, null, null, "test");
    CloudModel existingDevice = new CloudModel();
    existingDevice.metadata = new HashMap<>(Map.of(
        MetadataMapKeys.KEY_BYTES_KEY, "LEGACY_PRIVATE_KEY_BASE64",
        MetadataMapKeys.KEY_ALGORITHM_KEY, "RS256"));
    CloudDeviceSettings settings = new CloudDeviceSettings();
    manager.updateDevice(DEVICE_ID, settings, existingDevice);
    CloudModel scrubbed = (CloudModel) manager.getMockActions().stream()
        .map(MockAction.class::cast)
        .filter(action -> action.action == UPDATE_DEVICE_ACTION
            && DEVICE_ID.equals(action.deviceId))
        .findFirst()
        .orElseThrow().data;
    assertFalse("Stale key_bytes must be removed on update",
        scrubbed.metadata.containsKey(MetadataMapKeys.KEY_BYTES_KEY));
    assertFalse("Stale key_algorithm must be removed on update",
        scrubbed.metadata.containsKey(MetadataMapKeys.KEY_ALGORITHM_KEY));
  }

  @Test
  public void warningOnlyDevicePreservesCloudOperationAndOutcomeTest() throws Exception {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      Metadata metadata = registrar.getWorkingDevices().get(GATEWAY_ID).getMetadata();
      if (metadata.pointset == null) {
        metadata.pointset = new PointsetModel();
      }
      if (metadata.pointset.points == null) {
        metadata.pointset.points = new HashMap<>();
      }
      metadata.pointset.points.put("missing_units_point", new PointPointsetModel());
    });

    LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
    assertEquals(DeviceStatus.WARNING, gateway.getStatus());
    assertFalse(gateway.hasErrors());
    assertTrue(gateway.hasWarnings());

    DeviceOutcome outcome = gateway.getOutcome();
    assertEquals(DeviceStatus.WARNING, outcome.status);
    assertTrue("Expected CREATED or UPDATED, got " + outcome.action,
        outcome.action == DeviceAction.CREATED || outcome.action == DeviceAction.UPDATED);
    assertTrue(outcome.config_generated);
    assertTrue(outcome.metadata_normalized);
    assertEquals(TRUE, outcome.config_pushed);
    assertEquals(0, outcome.error_count);
    assertEquals(1, outcome.warning_count);

    Map<String, Object> summary = registrar.getLastErrorSummary();
    @SuppressWarnings("unchecked")
    Map<String, String> statuses = (Map<String, String>) summary.get("status");
    assertEquals("WARNING", statuses.get(GATEWAY_ID));
    Map<String, String> valWarnings = getCategorySummary(
        summary, Registrar.WARNINGS_KEY, ExceptionCategory.validation);
    assertNotNull(valWarnings);
    assertTrue(valWarnings.get(GATEWAY_ID).contains("missing_units_point"));
    @SuppressWarnings("unchecked")
    Map<String, Map<String, String>> errors =
        (Map<String, Map<String, String>>) summary.get(Registrar.ERRORS_KEY);
    if (errors != null) {
      assertTrue("No blocking errors expected for gateway: " + errors,
          errors.values().stream().noneMatch(byDevice -> byDevice.containsKey(GATEWAY_ID)));
    }

    String errorsMap = Files.readString(
        new File(gateway.getOutDir(), Registrar.DEVICE_ERRORS_MAP).toPath());
    assertTrue(errorsMap.startsWith("Warnings for " + GATEWAY_ID + " (1):"));
    assertTrue(errorsMap.contains("  [validation] "));
    assertFalse(errorsMap.contains("Errors for "));

    String csv = Files.readString(new File(MOCK_SITE, "out/registration_summary.csv").toPath());
    String[] lines = csv.split("\n");
    assertEquals("Device Id, Device Num Id, Status, Last Active, Detail, Action, "
        + "Config Generated, Metadata Normalized, Errors, Warnings", lines[0].trim());
    String gatewayRow = Arrays.stream(lines)
        .filter(line -> line.startsWith(GATEWAY_ID + ","))
        .findFirst()
        .orElseThrow();
    String[] cols = gatewayRow.split(", ");
    assertEquals(10, cols.length);
    assertFalse("Cloud operation must not be overwritten with ERROR on warnings only",
        ModelOperation.ERROR.toString().equals(cols[2]));
    assertEquals(outcome.action.toString(), cols[5]);
    assertEquals("true", cols[6]);
    assertEquals("true", cols[7]);
    assertEquals("0", cols[8]);
    assertEquals("1", cols[9]);
  }

  @Test
  public void blockingConfigErrorReportedWithoutConfigTest() throws Exception {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      Metadata metadata = registrar.getWorkingDevices().get(GATEWAY_ID).getMetadata();
      metadata.discovery = new DiscoveryModel();
      metadata.discovery.families = new HashMap<>();
      FamilyDiscoveryModel family = new FamilyDiscoveryModel();
      family.generation = new Date();
      metadata.discovery.families.put("vendor", family);
    });

    LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
    assertEquals(DeviceStatus.ERROR, gateway.getStatus());
    assertTrue(gateway.hasErrors());
    DeviceOutcome outcome = gateway.getOutcome();
    assertFalse(outcome.config_generated);
    assertTrue(outcome.metadata_normalized);
    assertEquals(Boolean.FALSE, outcome.config_pushed);
    assertTrue(outcome.error_count >= 1);

    Map<String, String> initErrors = getCategorySummary(
        registrar.getLastErrorSummary(), Registrar.ERRORS_KEY, ExceptionCategory.initializing);
    assertNotNull(initErrors);
    assertTrue(initErrors.get(GATEWAY_ID).contains("scan_interval_sec"));

    String errorsMap = Files.readString(
        new File(gateway.getOutDir(), Registrar.DEVICE_ERRORS_MAP).toPath());
    assertTrue(errorsMap.startsWith("Errors for " + GATEWAY_ID));
    assertTrue(errorsMap.contains("  [initializing] "));

    String csv = Files.readString(new File(MOCK_SITE, "out/registration_summary.csv").toPath());
    String gatewayRow = Arrays.stream(csv.split("\n"))
        .filter(line -> line.startsWith(GATEWAY_ID + ","))
        .findFirst()
        .orElseThrow();
    String[] cols = gatewayRow.split(", ");
    assertEquals(ModelOperation.ERROR.toString(), cols[2]);
    assertEquals("false", cols[6]);
  }

  @Test
  public void validateMetadataRunsSchemaAfterExtraValidationErrorTest() throws Exception {
    Registrar registrar = getRegistrar(ImmutableList.of());
    registrar.execute(() -> {
      Metadata metadata = registrar.getWorkingDevices().get(DEVICE_ID).getMetadata();
      PointPointsetModel blankUnits = new PointPointsetModel();
      blankUnits.units = "";
      metadata.pointset.points.put("blank_units_pt", blankUnits);
    });

    LocalDevice device = registrar.getWorkingDevices().get(DEVICE_ID);
    assertTrue(device.hasWarningCategory(ExceptionCategory.validation));
    assertFalse(device.hasCategory(ExceptionCategory.settings));
    String errorsMap = Files.readString(
        new File(device.getOutDir(), Registrar.DEVICE_ERRORS_MAP).toPath());
    assertTrue("Should keep extraValidation failure", errorsMap.contains("blank_units_pt"));
    assertTrue("Should still run JSON schema validation",
        errorsMap.contains("$.system.location.site"));
    String exceptionsTxt = Files.readString(
        new File(device.getOutDir(), "exceptions.txt").toPath());
    assertTrue("extraValidation stack trace should remain in exceptions.txt",
        exceptionsTxt.contains("blank_units_pt"));
    assertFalse("JSON schema ValidationException should not be logged to exceptions.txt",
        exceptionsTxt.contains("schema violations found"));
  }

  @Test
  public void strictWarningsPromotesWarningsToErrorsTest() throws Exception {
    Registrar registrar = getRegistrar(ImmutableList.of("-w"));
    registrar.execute();

    LocalDevice device = registrar.getWorkingDevices().get(DEVICE_ID);
    assertEquals(DeviceStatus.ERROR, device.getStatus());
    assertTrue(device.hasErrors());
    assertFalse(device.hasWarnings());

    Map<String, Object> summary = registrar.getLastErrorSummary();
    assertNull("Warnings map should be empty under -w", summary.get(Registrar.WARNINGS_KEY));
    Map<String, String> valErrors = getCategorySummary(
        summary, Registrar.ERRORS_KEY, ExceptionCategory.validation);
    assertNotNull(valErrors);
    assertTrue(valErrors.containsKey(DEVICE_ID));

    String errorsMap = Files.readString(
        new File(device.getOutDir(), Registrar.DEVICE_ERRORS_MAP).toPath());
    assertTrue(errorsMap.startsWith("Errors for " + DEVICE_ID));
    assertFalse(errorsMap.contains("Warnings for "));
  }

  @Test
  public void queryOnlyAndDryRunOutcomesTest() {
    Registrar queryRegistrar = getRegistrar(ImmutableList.of("-q", GATEWAY_ID));
    queryRegistrar.execute();
    DeviceOutcome queryOutcome = queryRegistrar.getWorkingDevices().get(GATEWAY_ID).getOutcome();
    assertEquals(DeviceAction.LOCAL_ONLY, queryOutcome.action);
    assertTrue(queryOutcome.config_generated);
    assertNull(queryOutcome.config_pushed);

    Registrar dryRegistrar = getRegistrar(true, ImmutableList.of("-j", GATEWAY_ID));
    dryRegistrar.execute();
    DeviceOutcome dryOutcome = dryRegistrar.getWorkingDevices().get(GATEWAY_ID).getOutcome();
    assertEquals(DeviceAction.DRY_RUN_CREATE, dryOutcome.action);
    assertEquals(Boolean.FALSE, dryOutcome.config_pushed);
    assertNoMutatingMockActions(dryRegistrar.getMockActions());

    Registrar dryUpdateRegistrar = getRegistrar(false, ImmutableList.of("-j", DEVICE_ID));
    dryUpdateRegistrar.execute();
    DeviceOutcome dryUpdateOutcome =
        dryUpdateRegistrar.getWorkingDevices().get(DEVICE_ID).getOutcome();
    assertEquals(DeviceAction.DRY_RUN_UPDATE, dryUpdateOutcome.action);
    assertEquals(Boolean.FALSE, dryUpdateOutcome.config_pushed);
    assertNoMutatingMockActions(dryUpdateRegistrar.getMockActions());

    Registrar dryRecreateRegistrar = getRegistrar(false, ImmutableList.of("-j", GATEWAY_ID));
    dryRecreateRegistrar.execute();
    DeviceOutcome dryRecreateOutcome =
        dryRecreateRegistrar.getWorkingDevices().get(GATEWAY_ID).getOutcome();
    assertEquals(DeviceAction.DRY_RUN_CREATE, dryRecreateOutcome.action);
    assertEquals(Boolean.FALSE, dryRecreateOutcome.config_pushed);
    assertNoMutatingMockActions(dryRecreateRegistrar.getMockActions());

    Registrar dryDeleteRegistrar = getRegistrar(false, ImmutableList.of("-d", "-j", DEVICE_ID));
    dryDeleteRegistrar.execute();
    DeviceOutcome dryDeleteOutcome =
        dryDeleteRegistrar.getWorkingDevices().get(DEVICE_ID).getOutcome();
    assertEquals(DeviceAction.DRY_RUN_DELETE, dryDeleteOutcome.action);
    assertNotNull(dryDeleteRegistrar.getLastErrorSummary());
    assertNoMutatingMockActions(dryDeleteRegistrar.getMockActions());
  }

  private void assertNoMutatingMockActions(List<MockAction> actions) {
    Set<ActionType> mutating = ImmutableSet.of(
        CREATE_DEVICE_ACTION, UPDATE_DEVICE_ACTION, DELETE_DEVICE_ACTION,
        BIND_DEVICE_ACTION, BLOCK_DEVICE_ACTION, CONFIG_DEVICE_ACTION);
    List<MockAction> found = actions.stream()
        .filter(action -> mutating.contains(action.action))
        .toList();
    assertEquals("Expected no mutating actions in dry run", ImmutableList.of(), found);
  }

  @Test
  public void summarizeErrorTreeUnwrapsWrappersAndPreservesContextTest() {
    ExceptionMap files = new ExceptionMap("expected files mismatch");
    files.put(ExceptionCategory.missing, new RuntimeException("Missing files: [rsa_public.pem]"));
    assertEquals("Missing files: [rsa_public.pem]",
        LocalDevice.summarizeErrorTree(ExceptionMap.format(files)));

    ExceptionList multi = new ExceptionList(List.of(
        new RuntimeException("Missing external processor a"),
        new RuntimeException("Missing external processor b")));
    assertEquals("Missing external processor a (+1 more)",
        LocalDevice.summarizeErrorTree(ExceptionMap.format(multi)));

    RuntimeException cause = new RuntimeException("bad ref");
    RuntimeException wrapped = new RuntimeException("While validating URL for point p1: bad ref",
        cause);
    ErrorTree tree = ExceptionMap.format(wrapped);
    assertEquals("While validating URL for point p1: bad ref",
        LocalDevice.summarizeErrorTree(tree));

    ErrorTree blankLeaf = new ErrorTree();
    blankLeaf.message = "";
    ErrorTree blankWrapper = new ErrorTree();
    blankWrapper.message = "   ";
    blankWrapper.child = blankLeaf;
    ErrorTree realSibling = new ErrorTree();
    realSibling.message = "real failure";
    ErrorTree blankParent = new ErrorTree();
    blankParent.message = "";
    blankParent.children.put("a", blankWrapper);
    blankParent.children.put("b", realSibling);
    assertEquals("real failure", LocalDevice.summarizeErrorTree(blankParent));

    ErrorTree labeledWrapper = new ErrorTree();
    labeledWrapper.message = "outer context";
    labeledWrapper.child = blankLeaf;
    assertEquals("outer context", LocalDevice.summarizeErrorTree(labeledWrapper));
  }

  @Test
  public void staticFileAndExtraFileAreWarningsUnlessStrictTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      File extraFile = new File(tempSite, "devices/" + GATEWAY_ID + "/unexpected_note.txt");
      Files.writeString(extraFile.toPath(), "temp");

      Registrar registrar = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-q", GATEWAY_ID));
      registrar.execute(() -> {
        Metadata metadata = registrar.getWorkingDevices().get(GATEWAY_ID).getMetadata();
        metadata.cloud.config = new ConfigCloudModel();
        metadata.cloud.config.static_file = "missing_static.json";
      });
      LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
      assertTrue("static_file should be warning without -w",
          gateway.hasWarningCategory(ExceptionCategory.metadata));
      assertTrue("extra file should be warning without -w",
          gateway.hasWarningCategory(ExceptionCategory.files));
      assertFalse("extra file should not be blocking error",
          gateway.hasErrorCategory(ExceptionCategory.files));
      assertTrue("missing static file should be blocking initializing error",
          gateway.hasErrorCategory(ExceptionCategory.initializing));

      Registrar strictRegistrar = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-q", "-w", GATEWAY_ID));
      strictRegistrar.execute(() -> {
        Metadata metadata = strictRegistrar.getWorkingDevices().get(GATEWAY_ID).getMetadata();
        metadata.cloud.config = new ConfigCloudModel();
        metadata.cloud.config.static_file = "missing_static.json";
      });
      LocalDevice strictGateway = strictRegistrar.getWorkingDevices().get(GATEWAY_ID);
      assertTrue("static_file should promote to error under -w",
          strictGateway.hasErrorCategory(ExceptionCategory.metadata));
      assertTrue("extra file should promote to error under -w",
          strictGateway.hasErrorCategory(ExceptionCategory.files));
      assertFalse(strictGateway.hasWarnings());
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void strictModeMergesOverlappingCategoryAndDeletesCleanErrorsMapTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      File devDir = new File(tempSite, "devices/" + GATEWAY_ID);
      File pubKey = new File(devDir, "ec_public.pem");
      final byte[] savedKey = Files.readAllBytes(pubKey.toPath());
      Files.delete(pubKey.toPath());
      File extraFile = new File(devDir, "unexpected_note.txt");
      Files.writeString(extraFile.toPath(), "temp");

      Registrar strict = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-q", "-w", GATEWAY_ID));
      strict.execute();
      LocalDevice strictDev = strict.getWorkingDevices().get(GATEWAY_ID);
      DeviceOutcome outcome = strictDev.getOutcome();
      assertEquals(2, outcome.error_count);
      assertEquals(0, outcome.warning_count);

      File errorsFile = new File(strictDev.getOutDir(), Registrar.DEVICE_ERRORS_MAP);
      String errorsMap = Files.readString(errorsFile.toPath());
      assertEquals(1, Arrays.stream(errorsMap.split("\n"))
          .filter(line -> line.startsWith("  [files] ")).count());
      assertTrue(errorsMap.contains("Missing files: [ec_public.pem]"));
      assertTrue(errorsMap.contains("Extra files: [unexpected_note.txt]"));

      Map<String, Object> onDisk = JsonUtil.loadFileRequired(
          Map.class, new File(tempSite, "out/registration_summary.json"));
      Map<String, String> diskFilesErrors = getCategorySummary(
          onDisk, Registrar.ERRORS_KEY, ExceptionCategory.files);
      assertNotNull(diskFilesErrors);
      assertTrue(diskFilesErrors.get(GATEWAY_ID).contains("Missing files: [ec_public.pem]"));
      assertTrue(diskFilesErrors.get(GATEWAY_ID).contains("(+1 more)"));
      Map<String, Object> diskOutcomes = (Map<String, Object>) onDisk.get(Registrar.OUTCOMES_KEY);
      Map<String, Object> diskGw = (Map<String, Object>) diskOutcomes.get(GATEWAY_ID);
      assertEquals("ERROR", diskGw.get("status"));
      assertEquals(2, diskGw.get("error_count"));

      Files.write(pubKey.toPath(), savedKey);
      Files.delete(extraFile.toPath());
      Registrar clean = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-q", GATEWAY_ID));
      clean.execute();
      assertEquals(DeviceStatus.CLEAN, clean.getWorkingDevices().get(GATEWAY_ID).getStatus());
      assertFalse("errors.map should be removed when device becomes clean", errorsFile.exists());
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void multipleValidationAndSchemaWarningsAndCsvSanitizationTest() throws Exception {
    Registrar registrar = getRegistrar(ImmutableList.of("-q", "AHU-22"));
    registrar.execute(() -> {
      Metadata metadata = registrar.getWorkingDevices().get("AHU-22").getMetadata();
      metadata.localnet.families.put("custom_proto", new FamilyLocalnetModel());
      metadata.localnet.families.put("ether", null);
      metadata.pointset.points.put("missing_units", new PointPointsetModel());
    });
    LocalDevice ahu22 = registrar.getWorkingDevices().get("AHU-22");
    assertEquals(DeviceStatus.WARNING, ahu22.getStatus());
    String errorsMap = Files.readString(
        new File(ahu22.getOutDir(), Registrar.DEVICE_ERRORS_MAP).toPath());
    assertTrue(errorsMap.contains("Unrecognized localnet protocol family custom_proto"));
    assertTrue(errorsMap.contains("AV12.present_value"));
    assertTrue(errorsMap.contains("missing_units"));

    File tempCsv = File.createTempFile("reg_summary_csv_", ".csv");
    try {
      CsvSummarizer csv = new CsvSummarizer();
      csv.outFile = tempCsv;
      CloudModel extra = new CloudModel();
      extra.num_id = "42";
      extra.operation = ModelOperation.ERROR;
      extra.detail = "first, second\r\nthird";
      csv.summarize(Map.of(), Map.of(), Map.of("EXT-1", extra));
      List<String> lines = Files.readAllLines(tempCsv.toPath());
      assertEquals("Newlines in detail must not split CSV row", 2, lines.size());
      String[] cols = lines.get(1).split(", ");
      assertEquals("Commas in detail must not shift CSV columns", 10, cols.length);
      assertEquals("first; second third", cols[4]);
      assertEquals("ERROR", cols[5]);
      assertEquals("1", cols[8]);
    } finally {
      Files.deleteIfExists(tempCsv.toPath());
    }
  }

  @Test
  public void executeFinallyWritesDeviceErrorsOnlyAndCreatesOutDirTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      File devDir = new File(tempSite, "devices/" + GATEWAY_ID);
      Files.writeString(new File(devDir, "metadata.json").toPath(), "{not json");
      File devOutDir = new File(devDir, "out");
      FileUtils.deleteDirectory(devOutDir);
      assertFalse(devOutDir.exists());

      Registrar registrar = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-q", GATEWAY_ID));
      ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
      PrintStream originalErr = System.err;
      RuntimeException thrown;
      try {
        System.setErr(new PrintStream(errBytes));
        thrown = assertThrows(RuntimeException.class, () -> registrar.execute(() -> {
          throw new IllegalStateException("abort before init");
        }));
      } finally {
        System.setErr(originalErr);
      }
      assertTrue(friendlyStackTrace(thrown).contains("abort before init"));
      assertFalse("Aborted run must not print registration summary marker",
          errBytes.toString().contains("Registration summary available in "));

      File errorsFile = new File(devOutDir, Registrar.DEVICE_ERRORS_MAP);
      assertTrue("errors.map should be written even when out/ was missing", errorsFile.exists());
      assertTrue(Files.readString(errorsFile.toPath()).contains("[loading]"));

      assertFalse("registration_summary.json must not be written on abort",
          new File(tempSite, "out/registration_summary.json").exists());
      assertFalse("registration_summary.csv must not be written on abort",
          new File(tempSite, "out/registration_summary.csv").exists());
      assertNull(registrar.getLastErrorSummary());
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void abortPreservesExistingErrorsMapAndSkipsWarningOnlyTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      File gwErrors = new File(tempSite, "devices/" + GATEWAY_ID + "/out/"
          + Registrar.DEVICE_ERRORS_MAP);
      Files.createDirectories(gwErrors.getParentFile().toPath());
      Files.writeString(gwErrors.toPath(), "prior clean device errors\n");

      BiFunction<ExecutionConfiguration, String, CloudIotManager> failingFetch =
          (config, toolName) -> new CloudIotManager(config, toolName) {
            @Override
            public Map<String, CloudModel> fetchCloudModels() {
              throw new RuntimeException("cloud fetch failed");
            }
          };

      Registrar cleanAbort = registrarWithCloudManager(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT), failingFetch);
      assertThrows(RuntimeException.class, cleanAbort::execute);
      LocalDevice cleanGw = cleanAbort.getWorkingDevices().get(GATEWAY_ID);
      assertFalse(cleanGw.hasErrors());
      assertFalse(cleanGw.hasWarnings());
      assertEquals("Existing errors.map must not be deleted on abort",
          "prior clean device errors\n", Files.readString(gwErrors.toPath()));

      Files.writeString(gwErrors.toPath(), "prior warning device errors\n");
      Registrar warningAbort = registrarWithCloudManager(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT), failingFetch);
      assertThrows(RuntimeException.class, () -> warningAbort.execute(() -> {
        PointPointsetModel blankUnits = new PointPointsetModel();
        blankUnits.units = "";
        warningAbort.getWorkingDevices().get(GATEWAY_ID).getMetadata().pointset.points
            .put("blank_units_point", blankUnits);
      }));
      assertTrue(warningAbort.getWorkingDevices().get(GATEWAY_ID).hasWarnings());
      assertEquals("Existing errors.map must not be overwritten with partial warning on abort",
          "prior warning device errors\n", Files.readString(gwErrors.toPath()));

      Files.delete(gwErrors.toPath());
      Registrar warningOnlyAbort = registrarWithCloudManager(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT), failingFetch);
      assertThrows(RuntimeException.class, () -> warningOnlyAbort.execute(() -> {
        PointPointsetModel blankUnits = new PointPointsetModel();
        blankUnits.units = "";
        warningOnlyAbort.getWorkingDevices().get(GATEWAY_ID).getMetadata().pointset.points
            .put("blank_units_point", blankUnits);
      }));
      assertFalse("Warning-only device must not create new errors.map on abort", gwErrors.exists());

      Files.writeString(gwErrors.toPath(), "prior blocking device errors\n");
      Files.writeString(new File(tempSite, "devices/" + GATEWAY_ID + "/metadata.json").toPath(),
          "{not json");
      Registrar blockingAbort = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-q", GATEWAY_ID));
      assertThrows(RuntimeException.class, () -> blockingAbort.execute(() -> {
        throw new IllegalStateException("abort before init");
      }));
      assertEquals("Existing errors.map must not be overwritten by new blocking error on abort",
          "prior blocking device errors\n", Files.readString(gwErrors.toPath()));
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void altRegistryAbortClearsPrimarySummaryAndPreservesOptimizeRunTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      File iotConfig = new File(tempSite, "cloud_iot_config.json");
      ExecutionConfiguration siteCfg = JsonUtil.loadFileRequired(
          ExecutionConfiguration.class, iotConfig);
      siteCfg.alt_registry = ALT_REGISTRY;
      JsonUtil.writeFile(siteCfg, iotConfig);

      final AtomicBoolean primaryRan = new AtomicBoolean();
      final AtomicBoolean primaryGwHasErrors = new AtomicBoolean(true);
      final AtomicInteger primaryUpdated = new AtomicInteger();
      final AtomicReference<Map<ModelOperation, Integer>> primaryOps = new AtomicReference<>();
      final AtomicReference<Registrar> registrarRef = new AtomicReference<>();
      Registrar registrar = registrarWithCloudManager(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-A", "-u"),
          (config, toolName) -> new CloudIotManager(config, toolName) {
            @Override
            public Map<String, CloudModel> fetchCloudModels() {
              if (ALT_REGISTRY.equals(config.registry_id)) {
                throw new RuntimeException("alt registry fetch failed");
              }
              primaryRan.set(true);
              Map<String, CloudModel> models = new HashMap<>(super.fetchCloudModels());
              models.get(GATEWAY_ID).num_id = "999999";
              return models;
            }

            @Override
            public void shutdown() {
              if (!ALT_REGISTRY.equals(config.registry_id)) {
                Registrar current = registrarRef.get();
                primaryOps.set(current.getOperationCounts());
                primaryUpdated.set(current.getUpdatedDevices());
                primaryGwHasErrors.set(current.getWorkingDevices().get(GATEWAY_ID).hasErrors());
              }
              super.shutdown();
            }
          });
      registrarRef.set(registrar);
      final RuntimeException thrown = assertThrows(RuntimeException.class, registrar::execute);
      assertTrue(primaryRan.get());
      assertFalse("Primary gateway should succeed without errors", primaryGwHasErrors.get());
      assertNotNull(primaryOps.get());
      assertFalse("Primary run must record operations", primaryOps.get().isEmpty());
      assertEquals("Primary run must increment updatedDevices", 1, primaryUpdated.get());
      assertTrue(friendlyStackTrace(thrown).contains("alt registry fetch failed"));
      assertNull("Aborted alt-registry run must clear lastErrorSummary",
          registrar.getLastErrorSummary());
      assertTrue("Aborted alt-registry run must clear operationCounts",
          registrar.getOperationCounts().isEmpty());
      assertEquals("Aborted alt-registry run must reset updatedDevices",
          0, registrar.getUpdatedDevices());
      assertFalse("Aborted alt-registry run must not leave stale registration_summary.json",
          new File(tempSite, "out/registration_summary.json").exists());
      assertFalse("Aborted alt-registry run must not leave stale registration_summary.csv",
          new File(tempSite, "out/registration_summary.csv").exists());

      Registrar afterAbort = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-o"));
      afterAbort.execute();
      assertTrue("Next -o run must still process devices after alt-registry abort",
          afterAbort.getWorkingDevices().containsKey(GATEWAY_ID));
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void writeDeviceErrorMapsContinuesAfterSingleDeviceFailureTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      String trailingId = "ZZZ-1";
      assertTrue(DEVICE_ID.compareTo(GATEWAY_ID) < 0 && GATEWAY_ID.compareTo(trailingId) < 0);
      List<String> failingIds = ImmutableList.of(DEVICE_ID, trailingId);
      for (String failingId : failingIds) {
        File failingDir = new File(tempSite, "devices/" + failingId);
        FileUtils.copyDirectory(new File(MOCK_SITE, "devices/" + DEVICE_ID), failingDir);
        Files.writeString(new File(failingDir, "metadata.json").toPath(), "{not json");
      }

      File gwErrors = new File(tempSite, "devices/" + GATEWAY_ID + "/out/"
          + Registrar.DEVICE_ERRORS_MAP);
      Files.createDirectories(gwErrors.getParentFile().toPath());
      Files.writeString(gwErrors.toPath(), "stale content\n");

      Registrar registrar = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-q"));
      ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
      PrintStream originalErr = System.err;
      RuntimeException thrown;
      try {
        System.setErr(new PrintStream(errBytes));
        thrown = assertThrows(RuntimeException.class, () -> registrar.execute(() -> {
          try {
            // Replace out/ with a file after loading so errors.map does not exist, ensuring
            // both writeErrors() and any abort-cleanup retry would fail on createDirectories().
            for (String failingId : failingIds) {
              File outPath = new File(tempSite, "devices/" + failingId + "/out");
              FileUtils.deleteDirectory(outPath);
              Files.writeString(outPath.toPath(), "not a directory");
            }
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
          PointPointsetModel blankUnits = new PointPointsetModel();
          blankUnits.units = "";
          registrar.getWorkingDevices().get(GATEWAY_ID).getMetadata().pointset.points
              .put("blank_units_point", blankUnits);
        }));
      } finally {
        System.setErr(originalErr);
      }
      Throwable primary = thrown.getCause();
      assertNotNull(primary);
      assertTrue(friendlyStackTrace(primary).contains(DEVICE_ID));
      assertTrue(friendlyStackTrace(primary).contains(Registrar.DEVICE_ERRORS_MAP));
      Throwable[] suppressed = primary.getSuppressed();
      assertEquals(1, suppressed.length);
      assertTrue(friendlyStackTrace(suppressed[0]).contains(trailingId));
      assertTrue(friendlyStackTrace(suppressed[0]).contains(Registrar.DEVICE_ERRORS_MAP));
      assertFalse("Abort cleanup must not retry after writeDeviceErrorMaps():\n" + errBytes,
          errBytes.toString().contains("during failure cleanup"));
      String gwContent = Files.readString(gwErrors.toPath());
      assertTrue("Remaining device must receive full writeErrors update:\n" + gwContent,
          gwContent.contains("Warnings for " + GATEWAY_ID));
      assertFalse(new File(tempSite, "out/registration_summary.json").exists());
      assertFalse(new File(tempSite, "out/registration_summary.csv").exists());
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void categoryPredicatesRespectExceptionsJsonPurgeTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      File devDir = new File(tempSite, "devices/" + GATEWAY_ID);
      Files.delete(new File(devDir, "ec_public.pem").toPath());
      Files.createDirectories(new File(devDir, "samples").toPath());
      Files.writeString(new File(tempSite, "exceptions.json").toPath(),
          "{\"GAT-\": {\"Missing files: \\\\[ec_public\\\\.pem\\\\]\": {},"
              + " \"Deprecated samples/ directory\": {}}}");

      Registrar registrar = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-q", GATEWAY_ID));
      registrar.execute();
      LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
      assertFalse(gateway.hasErrorCategory(ExceptionCategory.files));
      assertTrue(gateway.hasCategory(ExceptionCategory.files));
      assertFalse(gateway.hasWarningCategory(ExceptionCategory.samples));
      assertTrue(gateway.hasCategory(ExceptionCategory.samples));
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void optimizeRunDoesNotSkipDevicesAfterAbortedRunTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      Registrar aborted = registrarWithCloudManager(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT),
          (config, toolName) -> new CloudIotManager(config, toolName) {
            @Override
            public Map<String, CloudModel> fetchCloudModels() {
              throw new RuntimeException("cloud fetch failed");
            }
          });
      RuntimeException thrown = assertThrows(RuntimeException.class, aborted::execute);
      assertTrue(friendlyStackTrace(thrown).contains("cloud fetch failed"));
      File summaryJson = new File(tempSite, "out/registration_summary.json");
      assertFalse(summaryJson.exists());

      Registrar afterAbort = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-o"));
      afterAbort.execute();
      assertTrue("Next -o run must still process devices after an aborted run",
          afterAbort.getWorkingDevices().containsKey(GATEWAY_ID));
      DeviceAction action = afterAbort.getWorkingDevices().get(GATEWAY_ID).getOutcome().action;
      assertTrue(action == DeviceAction.CREATED || action == DeviceAction.UPDATED);
      assertTrue(summaryJson.exists());

      Registrar afterSuccess = new Registrar().processArgs(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-o"));
      afterSuccess.execute();
      assertTrue("Next -o run should skip unchanged devices after a successful run",
          afterSuccess.getWorkingDevices().isEmpty());
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void expungeDryRunPreservesExtrasAndSkipsCloudMutationsTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      File extraDir = new File(tempSite, "extras/EXT-1");
      Files.createDirectories(extraDir.toPath());
      File extraModelFile = new File(extraDir, "cloud_model.json");
      Files.writeString(extraModelFile.toPath(), "{}");

      Registrar registrar = registrarWithCloudManager(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-x", "-j"),
          (config, toolName) -> new CloudIotManager(config, toolName) {
            @Override
            public Map<String, CloudModel> fetchCloudModels() {
              Map<String, CloudModel> models = new HashMap<>(super.fetchCloudModels());
              models.put("EXT-1", new CloudModel());
              return models;
            }
          });
      registrar.execute();

      assertTrue("Dry-run expunge must preserve extras directory", extraModelFile.exists());
      assertNoMutatingMockActions(registrar.getMockActions());
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void processLocalDeviceInfersConfigPushedFromExceptionMapTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      DeviceOutcome configFailed = runWithRegisterFailure(tempSite, ExceptionCategory.configuring);
      assertEquals(DeviceAction.FAILED, configFailed.action);
      assertEquals(DeviceStatus.ERROR, configFailed.status);
      assertEquals(Boolean.FALSE, configFailed.config_pushed);

      DeviceOutcome updateFailed = runWithRegisterFailure(tempSite, ExceptionCategory.updating);
      assertEquals(DeviceAction.FAILED, updateFailed.action);
      assertEquals(DeviceStatus.ERROR, updateFailed.status);
      assertEquals(Boolean.TRUE, updateFailed.config_pushed);
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  private DeviceOutcome runWithRegisterFailure(File tempSite, ExceptionCategory failureCategory) {
    Registrar registrar = registrarWithCloudManager(
        ImmutableList.of(tempSite.getAbsolutePath(), MOCK_CLEAN, GATEWAY_ID),
        (config, toolName) -> new CloudIotManager(config, toolName) {
          @Override
          public boolean registerDevice(String deviceId, CloudDeviceSettings settings) {
            ExceptionMap failure = new ExceptionMap("registering");
            failure.put(failureCategory, new RuntimeException(failureCategory + " boom"));
            throw failure;
          }
        });
    registrar.execute();
    LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
    assertTrue(gateway.hasErrorCategory(ExceptionCategory.registering));
    return gateway.getOutcome();
  }

  @Test
  public void deleteFailureRecordsRegisteringErrorAndWritesDeviceErrorsTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      Files.deleteIfExists(new File(tempSite, "devices/" + GATEWAY_ID + "/out/"
          + Registrar.DEVICE_ERRORS_MAP).toPath());
      Registrar registrar = registrarWithCloudManager(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-d", GATEWAY_ID),
          (config, toolName) -> new CloudIotManager(config, toolName) {
            @Override
            public void deleteDevice(String deviceId, Set<String> unbindIds) {
              throw new RuntimeException("delete denied");
            }
          });
      RuntimeException thrown = assertThrows(RuntimeException.class, registrar::execute);
      assertTrue(friendlyStackTrace(thrown).contains("Did not delete all devices!"));

      LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
      assertTrue(gateway.hasErrorCategory(ExceptionCategory.registering));
      DeviceOutcome outcome = gateway.getOutcome();
      assertEquals(DeviceAction.FAILED, outcome.action);
      assertEquals(DeviceStatus.ERROR, outcome.status);
      assertEquals(1, outcome.error_count);
      assertNotNull(outcome.detail);
      assertTrue(outcome.detail.contains("delete denied"));

      File errorsFile = new File(gateway.getOutDir(), Registrar.DEVICE_ERRORS_MAP);
      assertTrue("errors.map should still be written on delete abort", errorsFile.exists());
      String errorsMap = Files.readString(errorsFile.toPath());
      assertTrue(errorsMap.contains("[registering]"));
      assertTrue(errorsMap.contains("delete denied"));
      assertFalse(new File(tempSite, "out/registration_summary.json").exists());
      assertFalse(new File(tempSite, "out/registration_summary.csv").exists());
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void deleteFailureOnExtraDevicePersistsCloudModelErrorTest() throws Exception {
    File tempSite = copyMinimalTestSite(GATEWAY_ID);
    try {
      Registrar registrar = registrarWithCloudManager(
          ImmutableList.of(tempSite.getAbsolutePath(), MOCK_PROJECT, "-x"),
          (config, toolName) -> new CloudIotManager(config, toolName) {
            @Override
            public Map<String, CloudModel> fetchCloudModels() {
              Map<String, CloudModel> models = new HashMap<>(super.fetchCloudModels());
              models.put("EXT-1", new CloudModel());
              return models;
            }

            @Override
            public void deleteDevice(String deviceId, Set<String> unbindIds) {
              throw new RuntimeException("extra delete denied");
            }
          });
      RuntimeException thrown = assertThrows(RuntimeException.class, registrar::execute);
      assertTrue(friendlyStackTrace(thrown).contains("Did not delete all devices!"));
      File extraModelFile = new File(tempSite, "extras/EXT-1/cloud_model.json");
      assertTrue("Failed extra delete should persist cloud_model.json", extraModelFile.exists());
      CloudModel persisted = JsonUtil.loadFileRequired(CloudModel.class, extraModelFile);
      assertEquals(ModelOperation.ERROR, persisted.operation);
      assertNotNull(persisted.detail);
      assertTrue(persisted.detail.contains("extra delete denied"));
      assertFalse("Must not fetch/write cloud_metadata during delete failure",
          new File(tempSite, "extras/EXT-1/cloud_metadata").exists());
      assertFalse(new File(tempSite, "out/registration_summary.json").exists());
    } finally {
      FileUtils.deleteDirectory(tempSite);
    }
  }

  @Test
  public void csvDetailFallsBackToSanitizedOutcomeDetailTest() throws Exception {
    Registrar registrar = getRegistrar(ImmutableList.of("-q", GATEWAY_ID));
    registrar.execute();
    LocalDevice gateway = registrar.getWorkingDevices().get(GATEWAY_ID);
    gateway.setAction(DeviceAction.FAILED);
    gateway.setOutcomeDetail("bad, config\r\nretry");

    File tempCsv = File.createTempFile("reg_summary_detail_", ".csv");
    try {
      CsvSummarizer csv = new CsvSummarizer();
      csv.outFile = tempCsv;

      csv.summarize(Map.of(GATEWAY_ID, gateway), Map.of(), Map.of());
      String[] localOnlyCols = Files.readAllLines(tempCsv.toPath()).get(1).split(", ");
      assertEquals(10, localOnlyCols.length);
      assertEquals("bad; config retry", localOnlyCols[4]);

      CloudModel noDetailCloud = new CloudModel();
      noDetailCloud.num_id = "10";
      csv.summarize(Map.of(GATEWAY_ID, gateway), Map.of(), Map.of(GATEWAY_ID, noDetailCloud));
      String[] nullCloudDetailCols = Files.readAllLines(tempCsv.toPath()).get(1).split(", ");
      assertEquals(10, nullCloudDetailCols.length);
      assertEquals("bad; config retry", nullCloudDetailCols[4]);

      CloudModel withDetailCloud = new CloudModel();
      withDetailCloud.num_id = "10";
      withDetailCloud.detail = "cloud wins";
      csv.summarize(Map.of(GATEWAY_ID, gateway), Map.of(), Map.of(GATEWAY_ID, withDetailCloud));
      String[] cloudDetailCols = Files.readAllLines(tempCsv.toPath()).get(1).split(", ");
      assertEquals("cloud wins", cloudDetailCols[4]);

      CloudModel blankDetailCloud = new CloudModel();
      blankDetailCloud.num_id = "10";
      blankDetailCloud.detail = "   ";
      csv.summarize(Map.of(GATEWAY_ID, gateway), Map.of(), Map.of(GATEWAY_ID, blankDetailCloud));
      assertEquals("bad; config retry",
          Files.readAllLines(tempCsv.toPath()).get(1).split(", ")[4]);

      gateway.setOutcomeDetail("   ");
      blankDetailCloud.detail = "";
      csv.summarize(Map.of(GATEWAY_ID, gateway), Map.of(), Map.of(GATEWAY_ID, blankDetailCloud));
      assertEquals(CsvSummarizer.NO_DETAIL,
          Files.readAllLines(tempCsv.toPath()).get(1).split(", ")[4]);

      gateway.setOutcomeDetail("");
      csv.summarize(Map.of(GATEWAY_ID, gateway), Map.of(), Map.of());
      assertEquals(CsvSummarizer.NO_DETAIL,
          Files.readAllLines(tempCsv.toPath()).get(1).split(", ")[4]);

      gateway.setOutcomeDetail("line1\rline2\nline3");
      csv.summarize(Map.of(GATEWAY_ID, gateway), Map.of(), Map.of());
      assertEquals("line1 line2 line3",
          Files.readAllLines(tempCsv.toPath()).get(1).split(", ")[4]);
    } finally {
      Files.deleteIfExists(tempCsv.toPath());
    }
  }

  private Registrar registrarWithCloudManager(List<String> args,
      BiFunction<ExecutionConfiguration, String, CloudIotManager> factory) {
    Registrar registrar = new Registrar();
    registrar.setCloudIotManagerFactory(factory);
    return registrar.processArgs(args);
  }

  private File copyMinimalTestSite(String deviceId) throws Exception {
    File tempSite = Files.createTempDirectory("registrar_test_site_").toFile();
    File srcSite = new File(MOCK_SITE);
    FileUtils.copyFile(new File(srcSite, "cloud_iot_config.json"),
        new File(tempSite, "cloud_iot_config.json"));
    File siteDefaults = new File(srcSite, "site_defaults.json");
    if (siteDefaults.exists()) {
      FileUtils.copyFile(siteDefaults, new File(tempSite, "site_defaults.json"));
    }
    FileUtils.copyDirectory(new File(srcSite, "devices/" + deviceId),
        new File(tempSite, "devices/" + deviceId));
    return tempSite;
  }

  private Boolean isNotBlocking(MockAction action) {
    return !TRUE.equals(((CloudModel) action.data).blocked);
  }

  private List<MockAction> filterActions(List<MockAction> mockActions, ActionType actionKey) {
    return mockActions.stream()
        .filter(action -> action.action.equals(actionKey))
        .collect(Collectors.toList());
  }

  private List<MockAction> executeRegistrarPopulated(ImmutableList<String> optArgs) {
    return executeRegistrar(false, optArgs);
  }

  private List<MockAction> executeRegistrarClean(ImmutableList<String> optArgs) {
    return executeRegistrar(true, optArgs);
  }

  @NotNull
  private List<MockAction> executeRegistrar(boolean clean, ImmutableList<String> optArgs) {
    Registrar registrar = getRegistrar(clean, optArgs);
    registrar.execute();
    return registrar.getMockActions();
  }
}
