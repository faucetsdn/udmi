package com.google.bos.udmi.service.core;

import static com.google.udmi.util.JsonUtil.parseJsonObjectStrict;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.bos.udmi.service.access.IotAccessBase;
import com.google.bos.udmi.service.access.IotAccessBase.ConfigConflictException;
import com.google.bos.udmi.service.access.IotAccessProvider.ConfigUpdateResult;
import com.google.bos.udmi.service.core.DeviceConfigService.ConfigMutationResult;
import com.google.bos.udmi.service.core.DeviceConfigService.InvalidRequestException;
import com.google.bos.udmi.service.core.DeviceConfigService.SchemaValidationException;
import com.google.bos.udmi.service.core.DeviceConfigService.ScopedEntrySpec;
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
  public void strictWholeBlockSchemaValidationNullStrippingAndAllowlist() {
    // Valid pointset config passes and strips explicit null properties
    Map<String, Object> cleaned = DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
        SubFolder.POINTSET,
        parseJsonObjectStrict("""
            {
              "version": "1.5.7",
              "timestamp": "2026-11-30T19:00:00Z",
              "sample_rate_sec": null,
              "points": {"zone_temp": {"set_value": 22.5, "units": null}}
            }
            """));
    assertFalse(cleaned.containsKey("sample_rate_sec"));

    // Disallowed subFolders rejected
    assertThrows(InvalidRequestException.class,
        () -> DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
            SubFolder.MONITORING,
            parseJsonObjectStrict("{\"version\":\"1.5.7\",\"timestamp\":\"2026-11-30T19:00:00Z\"}")
        ));
    assertThrows(InvalidRequestException.class,
        () -> DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
            SubFolder.INVALID,
            parseJsonObjectStrict("{\"version\":\"1.5.7\",\"timestamp\":\"2026-11-30T19:00:00Z\"}")
        ));

    // Top-level and nested extra_field rejected on UUFI
    assertThrows(InvalidRequestException.class,
        () -> DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
            SubFolder.SYSTEM,
            parseJsonObjectStrict("""
                {"version":"1.5.7","timestamp":"2026-11-30T19:00:00Z","extra_field":"break_json"}
                """)));
    assertThrows(InvalidRequestException.class,
        () -> DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
            SubFolder.UPDATE,
            parseJsonObjectStrict("""
                {
                  "version": "1.5.7",
                  "timestamp": "2026-11-30T19:00:00Z",
                  "system": {"extra_field": "reset_config"}
                }
                """)));

    // String-for-number and non-Z timestamps rejected strictly
    assertThrows(SchemaValidationException.class,
        () -> DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
            SubFolder.SYSTEM,
            parseJsonObjectStrict("""
                {"version":"1.5.7","timestamp":"2026-11-30T19:00:00Z","min_loglevel":"300"}
                """)));
    assertThrows(SchemaValidationException.class,
        () -> DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
            SubFolder.SYSTEM,
            parseJsonObjectStrict("""
                {"version":"1.5.7","timestamp":"2026-11-30T19:00:00+00:00","min_loglevel":300}
                """)));

    // Invalid schema property throws SchemaValidationException
    SchemaValidationException badProp = assertThrows(SchemaValidationException.class,
        () -> DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
            SubFolder.POINTSET,
            parseJsonObjectStrict("""
                {"version":"1.5.7","timestamp":"2026-11-30T19:00:00Z","points":{"zone_temp":22}}
                """)));
    assertTrue(badProp.getMessage().contains("Schema validation failed"));
  }

  @Test
  public void strictScopedEntrySchemaValidationAndStateSpecs() {
    ScopedEntrySpec ptSpec =
        DeviceConfigService.validateScopedConfigRequest(SubFolder.POINTSET, "zone_temp");
    Map<String, Object> validPt = DeviceConfigService.validateAndNormalizeScopedConfigNode(
        parseJsonObjectStrict(
            "{\"ref\":\"AI1106\",\"units\":\"Degrees-Celsius\",\"set_value\":22.5}"),
        ptSpec);
    assertEquals(22.5, validPt.get("set_value"));

    // Explicit null field stripped and treated as absent
    Map<String, Object> clearedPt = DeviceConfigService.validateAndNormalizeScopedConfigNode(
        parseJsonObjectStrict("{\"set_value\":null}"), ptSpec);
    assertEquals(Map.of(), clearedPt);

    // Root version forbidden on bare value-only entry
    assertThrows(SchemaValidationException.class,
        () -> DeviceConfigService.validateAndNormalizeScopedConfigNode(
            parseJsonObjectStrict("{\"version\":\"1.5.7\",\"set_value\":22.5}"), ptSpec));

    // Whole-block payload rejected on subSetKey
    assertThrows(SchemaValidationException.class,
        () -> DeviceConfigService.validateAndNormalizeScopedConfigNode(
            parseJsonObjectStrict("{\"points\":{\"zone_temp\":{\"set_value\":22.5}}}"), ptSpec));

    // Discovery family fragment accepts omitted optional family field
    ScopedEntrySpec discSpec =
        DeviceConfigService.validateScopedConfigRequest(SubFolder.DISCOVERY, "bacnet");
    Map<String, Object> discEntry = DeviceConfigService.validateAndNormalizeScopedConfigNode(
        parseJsonObjectStrict("{\"generation\":\"2026-11-30T19:02:00Z\"}"), discSpec);
    assertEquals("2026-11-30T19:02:00Z", discEntry.get("generation"));

    // Blobset entry validation
    ScopedEntrySpec blobSpec = DeviceConfigService.validateScopedConfigRequest(
        SubFolder.BLOBSET, "_iot_endpoint_config");
    assertThrows(SchemaValidationException.class,
        () -> DeviceConfigService.validateAndNormalizeScopedConfigNode(
            parseJsonObjectStrict("{\"phase\":\"final\",\"generation\":\"2026-11-30T19:02:00Z\"}"),
            blobSpec));
    DeviceConfigService.validateAndNormalizeScopedConfigNode(
        parseJsonObjectStrict("""
            {
              "phase": "final",
              "url": "https://example.com/blob.json",
              "sha256": "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890",
              "generation": "2026-11-30T19:02:00Z"
            }
            """), blobSpec);

    // Scoped state specs allow pointset/discovery/blobset and reject system
    assertEquals("points", DeviceConfigService.validateScopedStateRequest(
        SubFolder.POINTSET, "zone_temp").containerField());
    assertThrows(InvalidRequestException.class,
        () -> DeviceConfigService.validateScopedStateRequest(SubFolder.SYSTEM, "foo"));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void updateFromOptimisticConcurrencySubBlockDeleteAndNonStickyRejection() {
    IotAccessBase sticky = mock(IotAccessBase.class);
    when(sticky.supportsStickyConfig(any())).thenReturn(true);
    when(sticky.modifyConfigWithVersion(any(Envelope.class), any(), any(Function.class)))
        .thenAnswer(inv -> {
          Function<Entry<Long, String>, String> munger = inv.getArgument(2);
          String updated = munger.apply(new SimpleEntry<>(4L, "{\"pointset\":{\"points\":{}}}"));
          return updated == null ? null : new ConfigUpdateResult(updated, 11L);
        });

    Envelope env = new Envelope();
    env.deviceRegistryId = "ZZ-TRI-FECTA";
    env.deviceId = "AHU-1";
    env.subType = SubType.CONFIG;
    env.subFolder = SubFolder.POINTSET;
    env.subSetKey = "zone_temp";
    env.updateFrom = "4";

    ScopedEntrySpec ptSpec =
        DeviceConfigService.validateScopedConfigRequest(SubFolder.POINTSET, "zone_temp");
    ConfigMutationResult ok = DeviceConfigService.applyScopedEntryConfigChange(
        sticky, env, Map.of("set_value", 22.5), ptSpec, msg -> { });
    assertNotNull(ok.configJson());
    // Uses authoritative provider-returned version (11L), not prev + 1
    assertEquals(11L, ok.configVersion());

    // Mismatched numeric or opaque updateFrom throws ConfigConflictException carrying actualVersion
    env.updateFrom = "3";
    ConfigConflictException conflict = assertThrows(ConfigConflictException.class,
        () -> DeviceConfigService.applyScopedEntryConfigChange(
            sticky, env, Map.of("set_value", 22.5), ptSpec, msg -> { }));
    assertEquals(4L, conflict.getActualVersion());

    env.updateFrom = "opaque-wrong-token";
    ConfigConflictException opaqueConflict = assertThrows(ConfigConflictException.class,
        () -> DeviceConfigService.applyScopedEntryConfigChange(
            sticky, env, Map.of("set_value", 22.5), ptSpec, msg -> { }));
    assertEquals(4L, opaqueConflict.getActualVersion());

    // Non-sticky provider fails fast
    IotAccessBase nonSticky = mock(IotAccessBase.class);
    when(nonSticky.supportsStickyConfig(any())).thenReturn(false);
    env.updateFrom = null;
    assertThrows(InvalidRequestException.class,
        () -> DeviceConfigService.applyScopedEntryConfigChange(
            nonSticky, env, Map.of("set_value", 22.5), ptSpec, msg -> { }));

    // Delete on absent entry returns null configJson and observed version (4L)
    ConfigMutationResult absent = DeviceConfigService.applyScopedEntryConfigChange(
        sticky, env, null, ptSpec, msg -> { });
    assertNull(absent.configJson());
    assertEquals(4L, absent.configVersion());

    // Whole sub-block delete removes present sub-block and reports observedVersion when absent
    env.subSetKey = null;
    ConfigMutationResult deletedBlock = DeviceConfigService.applySubBlockConfigDelete(
        sticky, env, msg -> { });
    assertNotNull(deletedBlock.configJson());
    assertEquals(11L, deletedBlock.configVersion());
    assertFalse(deletedBlock.configJson().contains("\"pointset\""));

    env.subFolder = SubFolder.LOCALNET;
    ConfigMutationResult missingBlock = DeviceConfigService.applySubBlockConfigDelete(
        sticky, env, msg -> { });
    assertNull(missingBlock.configJson());
    assertEquals(4L, missingBlock.configVersion());

    env.subFolder = SubFolder.UPDATE;
    assertThrows(InvalidRequestException.class,
        () -> DeviceConfigService.applySubBlockConfigDelete(sticky, env, msg -> { }));
  }
}
