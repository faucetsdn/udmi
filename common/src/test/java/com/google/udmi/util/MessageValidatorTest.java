package com.google.udmi.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.util.List;
import org.junit.Test;
import udmi.schema.UdmiConfig;
import udmi.schema.UufiControl;

/**
 * Unit tests for MessageValidator.
 */
public class MessageValidatorTest {

  private static final String SCHEMA_ROOT = "../schema";

  @Test
  public void multipleOneOfFailuresPruneSubErrorsPerInstance() {
    MessageValidator validator = new MessageValidator(SCHEMA_ROOT);
    String payload = """
        {
          "version": "1.5.7",
          "timestamp": "2022-07-19T05:04:39Z",
          "logentries": [
            {
              "message": "first entry",
              "timestamp": "2022-07-19T05:04:39Z",
              "level": 200,
              "category": "invalid.category.one"
            },
            {
              "message": "second entry",
              "timestamp": "2022-07-19T05:04:39Z",
              "level": 200,
              "category": "invalid.category.two"
            }
          ]
        }
        """;
    List<String> errors = validator.validateMessage("events_system", payload);
    // Top-level summary + 2 oneOf violations (sub-branch errors pruned per instance location).
    assertEquals(3, errors.size());
    assertEquals("2 schema violations found", errors.get(0));
    assertTrue(errors.stream().anyMatch(e -> e.startsWith("$.logentries[0].category:")));
    assertTrue(errors.stream().anyMatch(e -> e.startsWith("$.logentries[1].category:")));
  }

  @Test
  public void utcTimestampNormalizedWhileNonUtcRejected() {
    MessageValidator validator = new MessageValidator(SCHEMA_ROOT);
    String validUtcOffsetPayload = """
        {
          "version": "1.5.7",
          "timestamp": "2022-07-19T05:04:39+0000"
        }
        """;
    assertTrue(validator.validateMessage("events_system", validUtcOffsetPayload).isEmpty());

    String invalidNonUtcOffsetPayload = """
        {
          "version": "1.5.7",
          "timestamp": "2022-07-19T05:04:39-0700"
        }
        """;
    List<String> errors = validator.validateMessage("events_system", invalidNonUtcOffsetPayload);
    assertEquals(2, errors.size());
    assertTrue(errors.get(1).contains("$.timestamp:"));
  }

  @Test
  public void strictValidatorRejectsStringForNumberAndNonUtcTimestamps() throws Exception {
    ObjectMapper mapper = new ObjectMapper();
    MessageValidator strict = MessageValidator.strictFromDirectory(SCHEMA_ROOT);
    MessageValidator lenient = new MessageValidator(SCHEMA_ROOT);

    String stringNumber = """
        {
          "cov_increment": "1.5"
        }
        """;
    assertTrue("Default validator remains lenient for legacy string-for-number",
        lenient.validateMessage("config_pointset_point", stringNumber).isEmpty());
    assertFalse("Strict validator must reject string for numeric field",
        strict.validateJsonNode("config_pointset_point", mapper.readTree(stringNumber)).isEmpty());

    String plusZeroOffset = """
        {
          "version": "1.5.7",
          "timestamp": "2026-12-05T10:00:00+0000"
        }
        """;
    assertFalse("Strict validator must reject +0000 without trailing Z",
        strict.validateJsonNode("events_system", mapper.readTree(plusZeroOffset)).isEmpty());

    String colonZeroOffset = """
        {
          "version": "1.5.7",
          "timestamp": "2026-12-05T10:00:00+00:00"
        }
        """;
    assertFalse("Strict validator must reject +00:00 without trailing Z",
        strict.validateJsonNode("events_system", mapper.readTree(colonZeroOffset)).isEmpty());

    String validUtcZ = """
        {
          "version": "1.5.7",
          "timestamp": "2026-12-05T10:00:00Z",
          "min_loglevel": 300
        }
        """;
    assertTrue(strict.validateJsonNode("config_system", mapper.readTree(validUtcZ)).isEmpty());
    assertTrue(MessageValidator.isStrictUtcDateTime("2026-12-05T10:00:00Z"));
    assertFalse(MessageValidator.isStrictUtcDateTime("2026-12-05T10:00:00+02:00"));
  }

  @Test
  public void noNonControlSchemaPermitsRootControlProperty() throws Exception {
    File schemaDir = new File(SCHEMA_ROOT);
    File[] schemaFiles = schemaDir.listFiles((dir, name) -> name.endsWith(".json"));
    assertTrue("Expected schema files in " + schemaDir.getAbsolutePath(),
        schemaFiles != null && schemaFiles.length > 0);
    ObjectMapper mapper = new ObjectMapper();
    for (File schemaFile : schemaFiles) {
      if ("control_uufi.json".equals(schemaFile.getName())) {
        continue;
      }
      JsonNode root = mapper.readTree(schemaFile);
      JsonNode properties = root.get("properties");
      assertFalse(
          "Schema " + schemaFile.getName()
              + " must not define root 'control' property (reserved for control_uufi.json)",
          properties != null && properties.has("control"));
    }
  }

  @Test
  public void uufiSchemasResolveToExpectedClasses() {
    assertEquals(UdmiConfig.class, Common.classForSchema("config_udmi"));
    assertEquals(UufiControl.class, Common.classForSchema("control_uufi"));
  }

  @Test
  public void customMessageKeywordOmitsPathPrefix() {
    MessageValidator validator = new MessageValidator(SCHEMA_ROOT);
    String payload = """
        {
          "deviceRegistryId": "ZZ-TRI-FECTA",
          "deviceId": "AHU-1",
          "providerId": "p1"
        }
        """;
    List<String> errors = validator.validateMessage("envelope", payload);
    assertEquals(2, errors.size());
    assertEquals("1 schema violations found", errors.get(0));
    assertEquals("deviceId and providerId are mutually exclusive", errors.get(1));
  }
}
