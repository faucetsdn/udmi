package com.google.bos.udmi.service.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.bos.udmi.service.proxy.TopicRewriter.ClientIdentity;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link TopicRewriter}.
 */
class TopicRewriterTest {

  @Test
  void parseClientIdStandard() {
    String clientId = "projects/udmi-test/locations/us-central1/registries/ZZ-TRI-FECTA"
        + "/devices/AHU-1";
    ClientIdentity parsed = TopicRewriter.parseClientId(clientId);
    assertEquals(clientId, parsed.rawClientId());
    assertEquals("udmi-test", parsed.projectId());
    assertEquals("us-central1", parsed.location());
    assertEquals("ZZ-TRI-FECTA", parsed.registryId());
    assertEquals("AHU-1", parsed.deviceId());
  }

  @Test
  void parseClientIdDomainScopedProjectAndNamespacedRegistry() {
    String clientId = "projects/example.com:udmi-project/locations/europe-west1"
        + "/registries/dev~SITE-01/devices/GW-01";
    ClientIdentity parsed = TopicRewriter.parseClientId(clientId);
    assertEquals("example.com:udmi-project", parsed.projectId());
    assertEquals("europe-west1", parsed.location());
    assertEquals("dev~SITE-01", parsed.registryId());
    assertEquals("GW-01", parsed.deviceId());
  }

  @Test
  void acceptsDottedUdmiDeviceAndRegistryIdsWhileRejectingTraversalAndWildcards() {
    String clientId = "projects/udmi-test/locations/us-central1/registries/dev~SITE.01"
        + "/devices/AHU.1";
    ClientIdentity parsed = TopicRewriter.parseClientId(clientId);
    assertEquals("dev~SITE.01", parsed.registryId());
    assertEquals("AHU.1", parsed.deviceId());

    assertEquals(
        Optional.of("/r/dev~SITE.01/d/AHU.1/events/pointset"),
        TopicRewriter.rewriteClientToBroker("/devices/AHU.1/events/pointset", "dev~SITE.01"));
    assertEquals(
        Optional.of("/devices/AHU.1/config"),
        TopicRewriter.rewriteBrokerToClient("/r/dev~SITE.01/d/AHU.1/config", "dev~SITE.01"));

    // Dot traversal and MQTT wildcards must remain rejected.
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId(
            "projects/p/locations/l/registries/r/devices/."));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId(
            "projects/p/locations/l/registries/r/devices/.."));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId(
            "projects/p/locations/l/registries/BAD+REG/devices/AHU-1"));
    assertTrue(TopicRewriter.rewriteClientToBroker("/devices/../config", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker("/devices/./config", "ZZ-TRI-FECTA").isEmpty());
  }

  @Test
  void parseClientIdRejectsMalformedAndTraversal() {
    assertThrows(IllegalArgumentException.class, () -> TopicRewriter.parseClientId(null));
    assertThrows(IllegalArgumentException.class, () -> TopicRewriter.parseClientId(""));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId("/r/ZZ-TRI-FECTA/d/AHU-1"));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId(
            "projects/p/locations/l/registries/r/devices/../etc"));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId(
            "projects/p/locations/l/registries/r/devices/a/b"));
    assertThrows(IllegalArgumentException.class,
        () -> TopicRewriter.parseClientId(
            "projects/p/locations/l/registries/r/devices/" + "A".repeat(300)));
  }

  @Test
  void rewriteClientToBrokerAndBack() {
    assertEquals(
        Optional.of("/r/ZZ-TRI-FECTA/d/AHU-1/events/pointset"),
        TopicRewriter.rewriteClientToBroker("/devices/AHU-1/events/pointset", "ZZ-TRI-FECTA"));
    assertEquals(
        Optional.of("/r/ZZ-TRI-FECTA/d/AHU-1/state"),
        TopicRewriter.rewriteClientToBroker("/devices/AHU-1/state", "ZZ-TRI-FECTA"));
    assertEquals(
        Optional.of("/r/ZZ-TRI-FECTA/d/AHU-1/config"),
        TopicRewriter.rewriteClientToBroker("/devices/AHU-1/config", "ZZ-TRI-FECTA"));
    assertEquals(
        Optional.of("/r/ZZ-TRI-FECTA/d/AHU-1/commands/#"),
        TopicRewriter.rewriteClientToBroker("/devices/AHU-1/commands/#", "ZZ-TRI-FECTA"));
    assertEquals(
        Optional.of("/r/ZZ-TRI-FECTA/d/SNS-4/attach"),
        TopicRewriter.rewriteClientToBroker("/devices/SNS-4/attach", "ZZ-TRI-FECTA"));
    assertEquals(
        Optional.of("/r/ZZ-TRI-FECTA/d/SNS-4/detach"),
        TopicRewriter.rewriteClientToBroker("/devices/SNS-4/detach", "ZZ-TRI-FECTA"));

    assertEquals(
        Optional.of("/devices/AHU-1/config"),
        TopicRewriter.rewriteBrokerToClient("/r/ZZ-TRI-FECTA/d/AHU-1/config", "ZZ-TRI-FECTA"));
    assertEquals(
        Optional.of("/devices/SNS-4/commands/reboot"),
        TopicRewriter.rewriteBrokerToClient(
            "/r/dev~SITE-01/d/SNS-4/commands/reboot", "dev~SITE-01"));
  }

  @Test
  void rewriteFailsClosedOnDisallowedAndCrossRegistryTopics() {
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "$CONTROL/dynamic-security/v1", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "/r/UDMI-REFLECT/d/ZZ-TRI-FECTA/reflect", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "/uufi/events", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "c/control/test", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "/devices/+/config", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "/devices/#", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "/devices/AHU-1", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "/devices/AHU-1/../OTHER/config", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteClientToBroker(
        "/devices/AHU-1//config", "ZZ-TRI-FECTA").isEmpty());

    // Downstream cross-registry or non-device topics must also fail closed.
    assertTrue(TopicRewriter.rewriteBrokerToClient(
        "/r/OTHER-REG/d/AHU-1/config", "ZZ-TRI-FECTA").isEmpty());
    assertTrue(TopicRewriter.rewriteBrokerToClient(
        "$SYS/broker/uptime", "ZZ-TRI-FECTA").isEmpty());
  }
}
