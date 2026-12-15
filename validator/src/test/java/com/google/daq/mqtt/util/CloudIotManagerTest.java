package com.google.daq.mqtt.util;

import static com.google.daq.mqtt.util.CloudIotManager.METADATA_SIZE_LIMIT;
import static com.google.daq.mqtt.util.CloudIotManager.REDACTED_MESSAGE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.udmi.util.MetadataMapKeys;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

/**
 * Unit tests for CloudIotManager metadata size limits and redaction warnings.
 */
public class CloudIotManagerTest {

  @Test
  public void preservesMetadataUpTo256KbAndWarnsOnRedaction() {
    String aboveOld32KbLimit = "x".repeat(40_000);
    String atExactLimit = "y".repeat(METADATA_SIZE_LIMIT);
    String overLimit = "z".repeat(METADATA_SIZE_LIMIT + 1);

    Map<String, String> metadata = new HashMap<>();
    metadata.put(MetadataMapKeys.UDMI_METADATA, aboveOld32KbLimit);
    metadata.put("at_limit", atExactLimit);
    metadata.put("oversized", overLimit);

    final String errOutput = captureStderr(
        () -> CloudIotManager.limitValueSizes("AHU-1", metadata));

    assertEquals(aboveOld32KbLimit, metadata.get(MetadataMapKeys.UDMI_METADATA));
    assertEquals(atExactLimit, metadata.get("at_limit"));
    assertEquals(REDACTED_MESSAGE, metadata.get("oversized"));
    assertTrue("expected warning naming redacted key: " + errOutput,
        errOutput.contains("WARNING:") && errOutput.contains("oversized"));
    assertTrue("expected warning naming device ID: " + errOutput,
        errOutput.contains("AHU-1"));
    assertTrue("expected warning reporting UTF-8 byte count and limit: " + errOutput,
        errOutput.contains(String.valueOf(METADATA_SIZE_LIMIT + 1))
            && errOutput.contains(String.valueOf(METADATA_SIZE_LIMIT)));
  }

  @Test
  public void multibyteUtf8CountsEncodedBytesNotChars() {
    // 131,072 '°' chars = 262,144 UTF-8 bytes (exact 256 KB limit) vs +1 byte.
    String utf8At256Kb = "°".repeat(131072);
    String utf8Over256Kb = utf8At256Kb + "a";
    Map<String, String> metadata = new HashMap<>();
    metadata.put("at_limit", utf8At256Kb);
    metadata.put("over_limit", utf8Over256Kb);

    String errOutput = captureStderr(() -> CloudIotManager.limitValueSizes(metadata));

    assertEquals(utf8At256Kb, metadata.get("at_limit"));
    assertEquals(REDACTED_MESSAGE, metadata.get("over_limit"));
    assertTrue("expected warning with encoded UTF-8 byte count: " + errOutput,
        errOutput.contains("over_limit") && errOutput.contains("262145"));
  }

  @Test
  public void handlesNullMetadataAndNullValuesSafely() {
    CloudIotManager.limitValueSizes(null);
    Map<String, String> metadata = new HashMap<>();
    metadata.put("null_val", null);
    metadata.put("ok", "small");

    String errOutput = captureStderr(() -> CloudIotManager.limitValueSizes("DEV-1", metadata));

    assertNull(metadata.get("null_val"));
    assertEquals("small", metadata.get("ok"));
    assertTrue("no warning expected when nothing is redacted: " + errOutput, errOutput.isEmpty());
  }

  private static String captureStderr(Runnable action) {
    PrintStream originalErr = System.err;
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    System.setErr(new PrintStream(buffer, true, StandardCharsets.UTF_8));
    try {
      action.run();
    } finally {
      System.setErr(originalErr);
    }
    return buffer.toString(StandardCharsets.UTF_8);
  }
}
