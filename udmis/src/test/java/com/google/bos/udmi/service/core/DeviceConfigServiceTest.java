package com.google.bos.udmi.service.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.bos.udmi.service.access.IotAccessBase;
import com.google.bos.udmi.service.access.IotAccessBase.ConfigConflictException;
import com.google.bos.udmi.service.core.DeviceConfigService.ConfigMutationResult;
import com.google.bos.udmi.service.core.DeviceConfigService.SubSetConfigSpec;
import java.util.AbstractMap.SimpleEntry;
import java.util.Map;
import java.util.Map.Entry;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;

/**
 * Unit tests for {@link DeviceConfigService}.
 */
public class DeviceConfigServiceTest {

  @Test
  public void strictWholeBlockSchemaValidationAndAllowlist() {
    // Valid pointset config passes
    DeviceConfigService.validateUufiWholeBlockConfigWrite(SubFolder.POINTSET, Map.of(
        "version", "1.5.7",
        "timestamp", "2026-11-30T19:00:00Z",
        "points", Map.of("zone_temp", Map.of("set_value", 22.5))));

    // Disallowed subFolders rejected
    assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.validateUufiWholeBlockConfigWrite(SubFolder.MONITORING, Map.of(
            "version", "1.5.7", "timestamp", "2026-11-30T19:00:00Z")));
    assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.validateUufiWholeBlockConfigWrite(SubFolder.INVALID, Map.of(
            "version", "1.5.7", "timestamp", "2026-11-30T19:00:00Z")));

    // Internal extra_field test backdoors rejected on UUFI
    assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.validateUufiWholeBlockConfigWrite(SubFolder.SYSTEM, Map.of(
            "version", "1.5.7",
            "timestamp", "2026-11-30T19:00:00Z",
            "extra_field", "break_json")));
    assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.validateUufiWholeBlockConfigWrite(SubFolder.SYSTEM, Map.of(
            "version", "1.5.7",
            "timestamp", "2026-11-30T19:00:00Z",
            "extra_field", "reset_config")));

    // Invalid schema property rejected
    IllegalArgumentException badProp = assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.validateUufiWholeBlockConfigWrite(SubFolder.POINTSET, Map.of(
            "version", "1.5.7",
            "timestamp", "2026-11-30T19:00:00Z",
            "points", Map.of("zone_temp", 22))));
    assertTrue(badProp.getMessage().contains("Schema validation failed"));
  }

  @Test
  public void strictSubSetEntrySchemaValidation() {
    SubSetConfigSpec ptSpec =
        DeviceConfigService.validateSubSetConfigRequest(SubFolder.POINTSET, "zone_temp");
    // Valid PointPointsetConfig passes
    DeviceConfigService.validateSubSetEntryPayload(
        Map.of("ref", "AI1106", "units", "Degrees-Celsius", "set_value", 22.5), ptSpec, true);

    // Root version forbidden on value-only entry
    assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.validateSubSetEntryPayload(
            Map.of("version", "1.5.7", "set_value", 22.5), ptSpec, true));

    // Whole-block payload accidentally sent to subSetKey rejected
    assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.validateSubSetEntryPayload(
            Map.of("points", Map.of("zone_temp", Map.of("set_value", 22.5))), ptSpec, true));

    // Blobset entry missing required url/sha256 rejected
    SubSetConfigSpec blobSpec = DeviceConfigService.validateSubSetConfigRequest(
        SubFolder.BLOBSET, "_iot_endpoint_config");
    assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.validateSubSetEntryPayload(
            Map.of("phase", "final", "generation", "2026-11-30T19:02:00Z"), blobSpec, true));

    // Complete blobset entry passes
    DeviceConfigService.validateSubSetEntryPayload(Map.of(
        "phase", "final",
        "url", "https://example.com/blob.json",
        "sha256", "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890",
        "generation", "2026-11-30T19:02:00Z"), blobSpec, true);
  }

  @Test
  @SuppressWarnings("unchecked")
  public void configVersionOptimisticConcurrencyAndNonStickyRejection() {
    IotAccessBase sticky = mock(IotAccessBase.class);
    when(sticky.supportsStickyConfig(any())).thenReturn(true);
    when(sticky.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      return munger.apply(new SimpleEntry<>(4L, "{\"pointset\":{\"points\":{}}}"));
    });

    Envelope env = new Envelope();
    env.deviceRegistryId = "ZZ-TRI-FECTA";
    env.deviceId = "AHU-1";
    env.subType = SubType.CONFIG;
    env.subFolder = SubFolder.POINTSET;
    env.subSetKey = "zone_temp";
    env.configVersion = "4";

    SubSetConfigSpec ptSpec =
        DeviceConfigService.validateSubSetConfigRequest(SubFolder.POINTSET, "zone_temp");
    ConfigMutationResult ok = DeviceConfigService.applySubSetConfigChange(
        sticky, env, Map.of("set_value", 22.5), ptSpec, msg -> { });
    assertNotNull(ok.configJson());
    assertEquals(5L, ok.configVersion());

    // Mismatched expected configVersion throws ConfigConflictException
    env.configVersion = "3";
    assertThrows(ConfigConflictException.class,
        () -> DeviceConfigService.applySubSetConfigChange(
            sticky, env, Map.of("set_value", 22.5), ptSpec, msg -> { }));

    // Non-sticky provider fails fast before calling modifyConfig
    IotAccessBase nonSticky = mock(IotAccessBase.class);
    when(nonSticky.supportsStickyConfig(any())).thenReturn(false);
    env.configVersion = null;
    assertThrows(IllegalArgumentException.class,
        () -> DeviceConfigService.applySubSetConfigChange(
            nonSticky, env, Map.of("set_value", 22.5), ptSpec, msg -> { }));

    // Delete on absent entry returns null configJson cleanly
    ConfigMutationResult absent = DeviceConfigService.applySubSetConfigChange(
        sticky, env, null, ptSpec, msg -> { });
    assertNull(absent.configJson());
    assertNull(absent.configVersion());
  }
}
