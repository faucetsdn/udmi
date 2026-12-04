package com.google.udmi.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.util.List;
import org.junit.Test;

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
}
