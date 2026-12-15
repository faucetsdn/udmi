package com.google.daq.mqtt.util;

import static com.google.daq.mqtt.util.CloudIotManager.EXTENDED_METADATA_SIZE_LIMIT;
import static com.google.daq.mqtt.util.CloudIotManager.METADATA_SIZE_LIMIT;
import static com.google.daq.mqtt.util.CloudIotManager.REDACTED_MESSAGE;
import static org.junit.Assert.assertEquals;

import com.google.udmi.util.MetadataMapKeys;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import udmi.schema.IotAccess.IotProvider;

/**
 * Unit tests for CloudIotManager provider-aware metadata size limits.
 */
public class CloudIotManagerTest {

  @Test
  public void extendedProvidersPreserveMetadataUpTo256Kb() {
    String largeMetadata = "x".repeat(METADATA_SIZE_LIMIT + 10_000);
    String oversizedMetadata = "x".repeat(EXTENDED_METADATA_SIZE_LIMIT + 1);

    for (IotProvider provider : new IotProvider[] {
        IotProvider.GREF, IotProvider.GBOS, IotProvider.MQTT, IotProvider.ZANZARA,
        IotProvider.ETCD, IotProvider.LOCAL, IotProvider.IMPLICIT, IotProvider.DYNAMIC,
        IotProvider.JWT}) {
      Map<String, String> metadata = new HashMap<>();
      metadata.put(MetadataMapKeys.UDMI_METADATA, largeMetadata);
      metadata.put("oversized", oversizedMetadata);

      CloudIotManager.limitValueSizes(metadata, provider);

      assertEquals("provider " + provider + " should preserve >32KB metadata",
          largeMetadata, metadata.get(MetadataMapKeys.UDMI_METADATA));
      assertEquals("provider " + provider + " should redact >256KB metadata",
          REDACTED_MESSAGE, metadata.get("oversized"));
    }
  }

  @Test
  public void defaultAndPubSubProvidersRedactAbove32Kb() {
    String withinLimit = "x".repeat(METADATA_SIZE_LIMIT);
    String aboveLimit = "x".repeat(METADATA_SIZE_LIMIT + 1);

    for (IotProvider provider : new IotProvider[] {IotProvider.PUBSUB, null}) {
      Map<String, String> metadata = new HashMap<>();
      metadata.put("ok", withinLimit);
      metadata.put(MetadataMapKeys.UDMI_METADATA, aboveLimit);

      CloudIotManager.limitValueSizes(metadata, provider);

      assertEquals(withinLimit, metadata.get("ok"));
      assertEquals(REDACTED_MESSAGE, metadata.get(MetadataMapKeys.UDMI_METADATA));
    }
  }

  @Test
  public void multibyteUtf8CountsEncodedBytesNotChars() {
    // 16,384 '°' chars = 32,768 UTF-8 bytes (> 32,767 byte default limit).
    String utf8Over32Kb = "°".repeat(16384);
    Map<String, String> defaultMetadata = new HashMap<>();
    defaultMetadata.put(MetadataMapKeys.UDMI_METADATA, utf8Over32Kb);
    CloudIotManager.limitValueSizes(defaultMetadata, IotProvider.PUBSUB);
    assertEquals(REDACTED_MESSAGE, defaultMetadata.get(MetadataMapKeys.UDMI_METADATA));

    // 131,072 '°' chars = 262,144 UTF-8 bytes (exact 256 KB limit) vs +1 byte.
    String utf8At256Kb = "°".repeat(131072);
    String utf8Over256Kb = utf8At256Kb + "a";
    Map<String, String> grefMetadata = new HashMap<>();
    grefMetadata.put("at_limit", utf8At256Kb);
    grefMetadata.put("over_limit", utf8Over256Kb);
    CloudIotManager.limitValueSizes(grefMetadata, IotProvider.GREF);
    assertEquals(utf8At256Kb, grefMetadata.get("at_limit"));
    assertEquals(REDACTED_MESSAGE, grefMetadata.get("over_limit"));
  }
}
